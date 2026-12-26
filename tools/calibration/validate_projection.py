#!/usr/bin/env python3
"""Read-only validation of explicit Fusion calibration hypotheses.

Uses bounded FFmpeg grayscale frames and SIFT point correspondences. Numerical
point/ray calculations do not render or warp images. Never writes app presets.
"""
from __future__ import annotations

import argparse
import dataclasses
import hashlib
import itertools
import json
import math
from pathlib import Path
import subprocess
import shutil
import sys
from typing import Any

import cv2
import numpy as np
from scipy.spatial.transform import Rotation
from scipy import signal


@dataclasses.dataclass(frozen=True)
class Hypothesis:
    name: str
    radial: str
    center: str = "encoded_midpoint"
    rotation_order: str = "nominal"
    inverse: bool = False


def run(command: list[str], timeout: int = 60) -> bytes:
    result = subprocess.run(command, capture_output=True, timeout=timeout, check=False)
    if result.returncode:
        raise RuntimeError(result.stderr.decode(errors="replace")[-3000:])
    return result.stdout


def frame(ffmpeg: str, file: Path, time: float, width: int) -> np.ndarray:
    probe = json.loads(run([ffmpeg.replace("ffmpeg", "ffprobe"), "-v", "error", "-select_streams", "v:0",
                           "-show_entries", "stream=width,height", "-of", "json", str(file)]))
    source = probe["streams"][0]
    height = round(width * source["height"] / source["width"])
    raw = run([ffmpeg, "-v", "error", "-ss", f"{time:.9f}", "-i", str(file), "-map", "0:v:0",
               "-frames:v", "1", "-vf", f"scale={width}:{height}", "-pix_fmt", "gray", "-f", "rawvideo", "pipe:1"])
    if len(raw) != width * height:
        raise ValueError(f"Missing diagnostic frame at {time}: {file.name}")
    return np.frombuffer(raw, np.uint8).reshape(height, width)


def features(gray: np.ndarray, reference: bool, rois: list[list[float]], affine_seams: bool = False) -> tuple[Any, np.ndarray]:
    height, width = gray.shape
    yy, xx = np.mgrid[:height, :width]
    if reference:
        mask = np.zeros_like(gray)
        for left, top, right, bottom in rois:
            mask[round(top*height):round(bottom*height), round(left*width):round(right*width)] = 255
    else:
        mask = (np.hypot(xx-width/2, yy-height/2) < width*0.49).astype(np.uint8)*255
    mask[(gray < 5) | (gray > 250)] = 0
    enhanced=cv2.createCLAHE(clipLimit=2.0,tileGridSize=(8,8)).apply(gray)
    points, descriptor = cv2.SIFT_create(nfeatures=12000, contrastThreshold=0.012, edgeThreshold=12).detectAndCompute(enhanced, mask)
    if affine_seams and not reference:
        seam_mask=mask.copy()
        seam_mask[(np.hypot(xx-width/2,yy-height/2)<width*.32) | (np.abs(xx-width/2)<width*.20)]=0
        affine=cv2.AffineFeature_create(cv2.SIFT_create(nfeatures=1200,contrastThreshold=.012,edgeThreshold=12),
                                       maxTilt=3,minTilt=1,tiltStep=math.sqrt(2),rotateStepBase=90)
        extra_points,extra=affine.detectAndCompute(enhanced,seam_mask)
        if extra is not None:
            points=list(points)+list(extra_points)
            descriptor=np.vstack([descriptor,extra]) if descriptor is not None else extra
    if descriptor is None:
        raise ValueError("No features in the diagnostic image")
    # RootSIFT reduces sensitivity to the reference export's color/tone changes.
    descriptor = np.sqrt(descriptor / np.maximum(descriptor.sum(axis=1, keepdims=True), 1e-12))
    return points, descriptor.astype(np.float32)


def matches(a: np.ndarray, b: np.ndarray, ratio: float, points_a: Any = None, points_b: Any = None) -> list[tuple[int, int, float]]:
    matcher = cv2.BFMatcher(cv2.NORM_L2)
    def accepted(x: np.ndarray, y: np.ndarray, positions: Any) -> dict[int, tuple[int, float]]:
        result = {}
        for neighbours in matcher.knnMatch(x, y, k=min(12,len(y))):
            if len(neighbours)<2:continue
            first=neighbours[0]
            # Affine/SIFT orientations at one corner are not distinct physical
            # alternatives for Lowe's ratio test.
            second=next((m for m in neighbours[1:] if positions is None or np.linalg.norm(np.array(positions[m.trainIdx].pt)-positions[first.trainIdx].pt)>2),None)
            if second is not None and first.distance<ratio*second.distance:
                result[first.queryIdx]=(first.trainIdx,first.distance/max(second.distance,1e-12))
        return result
    ab, ba = accepted(a,b,points_b), accepted(b,a,points_a)
    return [(i, j, confidence) for i, (j, confidence) in ab.items() if j in ba and ba[j][0] == i]


def spatially_consistent(linked: list[tuple[int,int,float]], points: Any, reference: Any, ref_width: int) -> list[tuple[int,int,float]]:
    """Reject isolated descriptor matches with a leave-one-out local affine fit.
    Uses only measured pixels, never a calibration hypothesis or its errors.
    """
    if len(linked)<15:
        return []
    source=np.array([points[i].pt for i,_,_ in linked])
    target=np.array([reference[j].pt for _,j,_ in linked])
    kept=[]
    for i,match in enumerate(linked):
        distance=np.linalg.norm(source-source[i],axis=1)
        nearest=np.argsort(distance)[1:19]
        if len(nearest)<8:
            continue
        delta=target[nearest]-target[i]
        delta[:,0]=(delta[:,0]+ref_width/2)%ref_width-ref_width/2
        affine,inliers=cv2.estimateAffine2D(source[nearest]-source[i],delta,method=cv2.RANSAC,
                                         ransacReprojThreshold=4,maxIters=200,confidence=.99,refineIters=10)
        if affine is not None and inliers is not None and int(inliers.sum())>=6 and np.linalg.norm(affine[:,2])<8:
            kept.append(match)
    return kept


def reference_rays(pixels: np.ndarray, width: int, height: int) -> np.ndarray:
    theta = ((pixels[:, 0]+0.5)/width - 0.5)*2*np.pi
    phi = (0.5-(pixels[:, 1]+0.5)/height)*np.pi
    return np.column_stack((np.cos(phi)*np.sin(theta), np.sin(phi), np.cos(phi)*np.cos(theta)))


def poly(angle: np.ndarray, coefficients: list[float], odd: bool = False) -> np.ndarray:
    a = angle*angle if odd else angle
    return angle*(coefficients[0]+a*(coefficients[1]+a*(coefficients[2]+a*coefficients[3])))


def scalar(profile: dict, key: str) -> float:
    return float(profile["geometry"][key][0])


def lens_rays(uv: np.ndarray, back: bool, profile: dict, hypothesis: Hypothesis, aspect: float) -> np.ndarray:
    lens = profile["back" if back else "front"]
    capw, caph = scalar(profile, "CAPW"), scalar(profile, "CAPH")
    calw, calh = scalar(profile, "CALW"), scalar(profile, "CALH")
    center = np.array([0.5, 0.5])
    if hypothesis.center == "centered_capture_crop":
        center += np.array([lens["centerX"]/capw, lens["centerY"]/caph])
    elif hypothesis.center == "calibration_origin":
        center = np.array([(calw/2+lens["centerX"])/capw, (calh/2+lens["centerY"])/caph])
    elif hypothesis.center == "encoded_x_calibration_y_down":
        center[1] += lens["centerY"]/caph
    elif hypothesis.center == "encoded_x_calibration_y_up":
        center[1] -= lens["centerY"]/caph
    dx, dy = uv[:, 0]-center[0], center[1]-uv[:, 1]
    if hypothesis.radial in ("nominal", "normalized_quartic"):
        x, y = dx/0.453, dy/(0.453*aspect)
        radial = np.hypot(x, y)
        if hypothesis.radial == "nominal":
            angle = np.where(radial<=1+1e-12, np.minimum(radial,1)*np.deg2rad(97.5), np.nan)
        else:
            domain = np.linspace(0, min(np.deg2rad(97.5),np.deg2rad(lens["maxHalfFovDeg"])), 16385)
            curve = poly(domain, lens["polynomial"])/poly(np.array(np.deg2rad(97.5)), lens["polynomial"])
            radial=np.where(radial<=1+1e-12,np.minimum(radial,1),np.nan)
            angle = np.interp(radial, curve, domain, right=np.nan)
    else:
        units_w, units_h = (capw, caph) if hypothesis.radial.startswith("absolute_capture") else (calw, calh)
        if hypothesis.radial.endswith("isotropic"):
            units_h=units_w/aspect
        x, y = dx*units_w, dy*units_h
        radial = np.hypot(x, y)
        domain = np.linspace(0, np.deg2rad(lens["maxHalfFovDeg"]), 16385)
        angle = np.interp(radial, poly(domain, lens["polynomial"]), domain, right=np.nan)
    radius = np.hypot(x, y)
    scale = np.sin(angle)/np.maximum(radius, 1e-12)
    rays = np.column_stack((x*scale, y*scale, np.cos(angle)))
    if back:
        if hypothesis.rotation_order == "nominal":
            rotation = Rotation.from_euler("Y", 180, degrees=True)
        else:
            values = {axis: scalar(profile, "ANG"+axis) for axis in "XYZ"}
            rotation = Rotation.from_euler(hypothesis.rotation_order, [values[a] for a in hypothesis.rotation_order], degrees=True)
            if hypothesis.inverse:
                rotation = rotation.inv()
        matrix=rotation.as_matrix()
        # Explicit point rotation avoids BLAS floating-status warnings on
        # intentional NaNs representing rays outside an invertible domain.
        rays=np.column_stack([sum(rays[:,j]*matrix[i,j] for j in range(3)) for i in range(3)])
    return rays


def angles(a: np.ndarray, b: np.ndarray) -> np.ndarray:
    error = np.degrees(np.arctan2(np.linalg.norm(np.cross(a, b), axis=1), np.sum(a*b, axis=1)))
    return np.where(np.isfinite(error), error, np.nan)


def transform_points(points: np.ndarray, matrix: np.ndarray) -> np.ndarray:
    return np.column_stack([sum(points[:,j]*matrix[j,i] for j in range(3)) for i in range(3)])


def fit_rotation(source: np.ndarray, target: np.ndarray) -> np.ndarray:
    covariance=np.array([[np.sum(source[:,i]*target[:,j]) for j in range(3)] for i in range(3)])
    u, _, vt = np.linalg.svd(covariance)
    correction = np.eye(3)
    correction[2, 2] = np.linalg.det(u)*np.linalg.det(vt)
    return transform_points(u*np.diag(correction),vt)  # row-vector convention


def robust_rotation(source: np.ndarray, target: np.ndarray) -> np.ndarray | None:
    valid = np.isfinite(source).all(axis=1) & np.isfinite(target).all(axis=1)
    source, target = source[valid], target[valid]
    if len(source) < 12:
        return None
    rng = np.random.default_rng(42)
    best = np.zeros(len(source), bool)
    for _ in range(250):
        sample = rng.choice(len(source), 3, replace=False)
        rotation = fit_rotation(source[sample], target[sample])
        inliers = angles(transform_points(source,rotation), target) < 4
        if inliers.sum() > best.sum():
            best = inliers
    if best.sum() < 12:
        return None
    for _ in range(3):
        rotation = fit_rotation(source[best], target[best])
        best = angles(transform_points(source,rotation), target) < 4
        if best.sum() < 12:
            return None
    return fit_rotation(source[best], target[best])


def stats(values: list[float] | np.ndarray) -> dict:
    values = np.asarray(values, float)
    total=len(values)
    values=values[np.isfinite(values)]
    if not len(values):
        return {"count": 0, "unsupportedCount":total, "rmsDeg": None, "medianDeg": None, "p90Deg": None}
    return {"count": len(values), "unsupportedCount":total-len(values), "rmsDeg": float(np.sqrt(np.mean(values**2))),
            "medianDeg": float(np.median(values)), "p90Deg": float(np.percentile(values, 90))}


def seam_labels(uv: np.ndarray, back: bool, profile: dict, aspect: float) -> np.ndarray:
    x=uv[:,0]-.5
    y=(.5-uv[:,1])/aspect
    radius=np.hypot(x,y)
    alpha=radius/.453*np.deg2rad(97.5)
    rays=np.column_stack((x*np.sin(alpha)/np.maximum(radius,1e-12), y*np.sin(alpha)/np.maximum(radius,1e-12), np.cos(alpha)))
    if back:
        rays[:,[0,2]]*=-1
    near = (np.abs(rays[:, 2]) < np.sin(np.deg2rad(20))) & (np.abs(rays[:, 0]) > 0.3)
    return np.where(near, np.where(rays[:, 0] < 0, -1, 1), 0)


def review_suggestions(args: argparse.Namespace, time: float, out: Path) -> list[dict]:
    """Produce unapproved source/reference patch pairs, without a projection model."""
    ref=frame(args.ffmpeg,args.reference,time+args.reference_offset,args.reference_width)
    rois=args.frame_rois.get(f"{time:g}",args.reference_rois)
    rp,rd=features(ref,True,rois)
    gray=frame(args.ffmpeg,args.front,time,args.source_width)
    points,descriptor=features(gray,False,rois,args.affine_seams)
    linked=matches(descriptor,rd,args.ratio,points,rp)
    unique=[];seen_source=[];seen_reference=[]
    for i,j,ratio in sorted(linked,key=lambda m:m[2]):
        uv=np.array([[(points[i].pt[0]+.5)/gray.shape[1],(points[i].pt[1]+.5)/gray.shape[0]]])
        if seam_labels(uv,False,{},gray.shape[1]/gray.shape[0])[0]!=1:continue
        source=np.array(points[i].pt);target=np.array(rp[j].pt)
        if any(np.linalg.norm(source-p)<18 for p in seen_source) or any(np.linalg.norm(target-p)<12 for p in seen_reference):continue
        seen_source.append(source);seen_reference.append(target)
        unique.append({"id":f"{time:g}-front-right-{len(unique)+1}","time":time,"lens":"front",
                       "sourcePixel":source.tolist(),"referencePixel":target.tolist(),
                       "sourceSize":[gray.shape[1],gray.shape[0]],"referenceSize":[ref.shape[1],ref.shape[0]],
                       "descriptorRatio":ratio,"approved":False})
        if len(unique)>=24:break
    cv2.imwrite(str(out/f"front-{time:g}.jpg"),gray)
    cv2.imwrite(str(out/f"reference-{time:g}.jpg"),ref)
    draw_review_sheets(unique,gray,ref,time,out)
    return unique


def draw_review_sheets(items: list[dict], gray: np.ndarray, ref: np.ndarray, time: float, out: Path) -> None:
    def patch(image: np.ndarray, point: list[float], size: int) -> np.ndarray:
        crop=cv2.getRectSubPix(image,(size,size),tuple(point))
        crop=cv2.createCLAHE(clipLimit=2.,tileGridSize=(4,4)).apply(crop)
        colored=cv2.cvtColor(cv2.resize(crop,(192,192)),cv2.COLOR_GRAY2BGR)
        cv2.drawMarker(colored,(96,96),(0,0,255),cv2.MARKER_CROSS,12,1)
        return colored
    for start in range(0,len(items),6):
        rows=[]
        for item in items[start:start+6]:
            source=patch(gray,item["sourcePixel"],96)
            images=[source,cv2.rotate(source,cv2.ROTATE_90_CLOCKWISE),cv2.rotate(source,cv2.ROTATE_180),
                    cv2.rotate(source,cv2.ROTATE_90_COUNTERCLOCKWISE),patch(ref,item["referencePixel"],96),patch(ref,item["referencePixel"],192)]
            row=np.zeros((220,1152,3),np.uint8);row[28:]=np.hstack(images)
            cv2.putText(row,f"{item['id']}  source 0/90/180/270 | reference | context  ratio={item['descriptorRatio']:.3f}",(5,19),cv2.FONT_HERSHEY_SIMPLEX,.45,(255,255,255),1)
            rows.append(row)
        cv2.imwrite(str(out/f"review-oriented-{time:g}-{start//6+1}.jpg"),np.vstack(rows))


def append_reviewed(lens: dict, reference_size: list[int], time: float, manual: list[dict]) -> None:
    accepted=[]
    width,height=lens["imageSize"]
    for item in manual:
        if item.get("approved") is not True:continue
        if item.get("lens") not in ("front","back"):raise ValueError("Invalid reviewed lens")
        if item["time"]!=time or (item["lens"]=="back")!=lens["back"]:continue
        if item["sourceSize"]!=[width,height] or item["referenceSize"]!=reference_size:
            raise ValueError("Manual-review dimensions do not match decoded frames")
        source=np.array(item["sourcePixel"],float);target=np.array(item["referencePixel"],float)
        if not np.isfinite(np.r_[source,target]).all() or np.any(source<0) or np.any(source>=[width,height]) or np.any(target<0) or np.any(target>=reference_size):
            raise ValueError("Invalid manual landmark coordinates")
        existing=(np.asarray(lens["uv"]).reshape(-1,2)*[width,height]-.5)
        nearby=np.flatnonzero(np.linalg.norm(existing-source,axis=1)<2)
        if len(nearby):
            if any(np.linalg.norm(np.array(lens["reference"][i])-target)>2 for i in nearby):
                raise ValueError("Manual review conflicts with an existing landmark")
            continue
        lens["uv"].append(((source+.5)/[width,height]).tolist())
        lens["reference"].append(target.tolist());lens["ratios"].append(item.get("descriptorRatio",1))
        accepted.append(item["id"])
    lens["manuallyReviewedIds"]=accepted


def collect(args: argparse.Namespace, time: float, out: Path) -> dict:
    ref = frame(args.ffmpeg, args.reference, time+args.reference_offset, args.reference_width)
    rois=args.frame_rois.get(f"{time:g}",args.reference_rois)
    rp, rd = features(ref, True, rois)
    output = {"time": time, "referenceSize": [ref.shape[1], ref.shape[0]], "lenses": [], "pairs": [], "referenceRois":rois}
    cv2.imwrite(str(out/f"reference-{time:g}.jpg"), ref)
    for back, file in [(False, args.front), (True, args.back)]:
        gray = frame(args.ffmpeg, file, time, args.source_width)
        points, descriptor = features(gray, False, args.reference_rois, args.affine_seams)
        linked = matches(descriptor, rd, args.ratio, points, rp)
        # Do not keep multiple orientation descriptors of the same reference pixel.
        unique = {}
        for source_id, ref_id, confidence in sorted(linked, key=lambda x:x[2]):
            key = tuple(round(v/2) for v in rp[ref_id].pt)
            unique.setdefault(key, (source_id, ref_id, confidence))
        raw_count=len(unique)
        linked = spatially_consistent(list(unique.values()),points,rp,ref.shape[1])
        uv = np.array([[(points[i].pt[0]+0.5)/gray.shape[1], (points[i].pt[1]+0.5)/gray.shape[0]] for i, _, _ in linked], float).reshape(-1, 2)
        reference = np.array([rp[j].pt for _, j, _ in linked], float).reshape(-1, 2)
        lens={"back":back,"uv":uv.tolist(),"reference":reference.tolist(),"aspect":gray.shape[1]/gray.shape[0],
              "imageSize":[gray.shape[1],gray.shape[0]],"rawMatches":raw_count,"ratios":[r for _,_,r in linked]}
        append_reviewed(lens,output["referenceSize"],time,args.manual_matches)
        output["lenses"].append(lens)
        cv2.imwrite(str(out/f"{'back' if back else 'front'}-{time:g}.jpg"), gray)
        annotated = cv2.cvtColor(ref, cv2.COLOR_GRAY2BGR)
        for x, y in reference:
            cv2.circle(annotated, (round(x), round(y)), 3, (0,255,255) if back else (255,255,0), 1)
        cv2.imwrite(str(out/f"{'back' if back else 'front'}-reference-matches-{time:g}.jpg"), annotated)
    output["pairs"] = paired_landmarks(output["lenses"])
    return output


def paired_landmarks(lenses: list[dict]) -> list[list[int]]:
    # SIFT may emit several orientation descriptors at exactly the same corner.
    # Link by reference pixel, rather than requiring identical descriptor IDs.
    maps=[{tuple(round(v*2) for v in point):i for i,point in enumerate(lens["reference"])} for lens in lenses]
    return [[maps[0][key],maps[1][key]] for key in maps[0].keys() & maps[1].keys()]


def evaluate(frames: list[dict], profile: dict, h: Hypothesis, training: set[float]) -> dict:
    errors = {phase: {kind: {seam: [] for seam in ("left", "right")} for kind in ("paired", "reference")}
              for phase in ("training", "validation")}
    per_frame = []
    reference_rows=[]
    for item in frames:
        rays, labels, ref_rays = [], [], []
        for lens in item["lenses"]:
            uv = np.array(lens["uv"], float).reshape(-1, 2)
            rays.append(lens_rays(uv, lens["back"], profile, h, lens["aspect"]))
            labels.append(seam_labels(uv, lens["back"], profile, lens["aspect"]))
            ref_rays.append(reference_rays(np.array(lens["reference"], float).reshape(-1, 2), *item["referenceSize"]))
        phase = "training" if item["time"] in training else "validation"
        pose_source = np.vstack([r[l == 0] for r, l in zip(rays, labels)])
        pose_target = np.vstack([r[l == 0] for r, l in zip(ref_rays, labels)])
        rotation = robust_rotation(pose_source, pose_target)
        probe_pose=h.center=="encoded_midpoint" and h.rotation_order in ("nominal","XYZ") and not h.inverse
        separate=[robust_rotation(ray,target) for ray,target in zip(rays,ref_rays)] if probe_pose else [None,None]
        mismatch=None
        if all(r is not None for r in separate):
            relative=transform_points(separate[0],separate[1].T)
            mismatch=float(np.degrees(np.arccos(np.clip((np.trace(relative)-1)/2,-1,1))))
        frame_result = {"relativePoseMismatchDeg":mismatch,"time": item["time"], "phase": phase, "matches": [len(r) for r in rays], "pairs": len(item["pairs"]), "poseRegistered": rotation is not None}
        local_pairs = {"left": [], "right": []}
        for fi, bi in item["pairs"]:
            label = labels[0][fi]
            if label == 0 or label != labels[1][bi]:
                continue
            seam = "left" if label == -1 else "right"
            error = float(angles(rays[0][fi:fi+1], rays[1][bi:bi+1])[0])
            errors[phase]["paired"][seam].append(error)
            local_pairs[seam].append(error)
        local_reference={"left":[],"right":[]}
        for seam, sign in (("left", -1), ("right", 1)):
            if rotation is not None:
                for lens_index,(ray,target,label) in enumerate(zip(rays,ref_rays,labels)):
                    indices=np.flatnonzero(label==sign)
                    measured=angles(transform_points(ray[indices],rotation),target[indices])
                    errors[phase]["reference"][seam].extend(measured.tolist())
                    local_reference[seam].extend(measured.tolist())
                    for index,error in zip(indices,measured):
                        reference_rows.append({"key":f"{item['time']:g}:{lens_index}:{index}","phase":phase,"time":item["time"],"lens":"back" if lens_index else "front","seam":seam,"errorDeg":float(error) if np.isfinite(error) else None})
        frame_result["reference"]={key:stats(v) for key,v in local_reference.items()}
        frame_result["paired"] = {key: stats(v) for key, v in local_pairs.items()}
        per_frame.append(frame_result)
    return {"hypothesis": dataclasses.asdict(h), "scores": {phase: {kind: {seam: stats(v) for seam,v in groups.items()} for kind,groups in kinds.items()} for phase,kinds in errors.items()}, "frames": per_frame,"referenceRows":reference_rows}


def acceptance(candidate: dict, baseline: dict, minimum: int = 12) -> dict:
    reasons=[]
    comparisons={}
    for seam in ("left","right"):
        base={row["key"]:row for row in baseline["referenceRows"] if row["phase"]=="validation" and row["seam"]==seam and row["errorDeg"] is not None}
        proposed={row["key"]:row for row in candidate["referenceRows"] if row["phase"]=="validation" and row["seam"]==seam}
        common=[key for key in base if key in proposed and proposed[key]["errorDeg"] is not None]
        old=stats([base[key]["errorDeg"] for key in common])
        new=stats([proposed[key]["errorDeg"] for key in common])
        comparisons[seam]={"baseline":old,"candidate":new,"missingBaselineSupport":len(base)-len(common)}
        if any(proposed[key]["lens"]!=base[key]["lens"] or proposed[key]["time"]!=base[key]["time"] for key in common):
            reasons.append(f"{seam}: landmark identity changed")
        if len(common)<minimum or len(common)!=len(base):
            reasons.append(f"{seam}: insufficient/common reference validation support")
        elif not (new["rmsDeg"]<old["rmsDeg"]*.9 and new["medianDeg"]<old["medianDeg"] and new["p90Deg"]<=old["p90Deg"]):
            reasons.append(f"{seam}: needs >=10% RMS reduction and improved median without worse p90")
        for lens in ("front","back"):
            if sum(base[key]["lens"]==lens for key in common)<6:
                reasons.append(f"{seam}: insufficient {lens} lens support")
        times={base[key]["time"] for key in common}
        supported=sum(sum(base[key]["time"]==time for key in common)>=3 for time in times)
        if supported<2:
            reasons.append(f"{seam}: needs support on at least two validation frames")
    return {"passed":not reasons,"reasons":reasons,"commonReferenceComparison":comparisons}


def hypotheses() -> list[Hypothesis]:
    result = [Hypothesis("nominal", "nominal"), Hypothesis("metadata_normalized", "normalized_quartic")]
    rotations = [("nominal", False)] + [("".join(order), inverse) for order in itertools.permutations("XYZ") for inverse in (False, True)]
    for radial in ("normalized_quartic", "absolute_capture", "absolute_capture_isotropic", "absolute_calibration"):
        for center in ("encoded_midpoint", "centered_capture_crop", "calibration_origin", "encoded_x_calibration_y_down", "encoded_x_calibration_y_up"):
            for order, inverse in rotations:
                name = f"{radial}__{center}__{order}{'_inverse' if inverse else ''}"
                result.append(Hypothesis(name, radial, center, order, inverse))
    return result


def score_training(result: dict) -> float:
    scores = [result["scores"]["training"]["reference"][seam] for seam in ("left", "right")]
    if any(s["count"] < 6 or s.get("unsupportedCount",0) for s in scores):
        return math.inf
    return sum(s["rmsDeg"] for s in scores)


def audio_alignment(ffmpeg: str, source: Path, reference: Path, time: float, rate: int = 8000, duration: float = 20) -> dict:
    def samples(file: Path) -> np.ndarray:
        raw=run([ffmpeg,"-v","error","-ss",f"{time:.9f}","-i",str(file),"-map","0:a:0","-t",str(duration),"-af","pan=mono|c0=c0","-ar",str(rate),"-f","f32le","pipe:1"])
        audio=np.frombuffer(raw,np.float32).astype(float)
        return signal.sosfilt(signal.butter(3,[100,3000],fs=rate,btype="bandpass",output="sos"),audio)
    a,b=samples(source),samples(reference)
    n=min(len(a),len(b));a=a[:n];b=b[:n]
    if n<rate: raise ValueError("Insufficient audio")
    a-=a.mean();b-=b.mean()
    corr=signal.correlate(b,a,mode="full",method="fft")
    lags=signal.correlation_lags(n,n,mode="full")
    keep=np.abs(lags)<=rate*2
    lags=lags[keep];corr=corr[keep]
    aa=np.r_[0,np.cumsum(a*a)];bb=np.r_[0,np.cumsum(b*b)]
    astart=np.maximum(-lags,0);bstart=np.maximum(lags,0);length=n-np.abs(lags)
    norm=np.sqrt((aa[astart+length]-aa[astart])*(bb[bstart+length]-bb[bstart]))
    normalized=corr/np.maximum(norm,1e-20)
    best=int(np.argmax(np.abs(normalized)))
    strength=float(normalized[best])
    measurable=bool(np.std(a)>1e-8 and np.std(b)>1e-8 and abs(strength)>.15)
    return {"source":str(source),"windowStartSec":time,"durationSec":n/rate,
            "referenceOffsetSec":float(lags[best]/rate) if measurable else None,"normalizedCorrelation":strength,"measurable":measurable,
            "note":"Positive offset means reference(time+offset) matches source(time). Audio timing alone does not prove identical video-frame selection."}


def summarize(report: dict) -> None:
    def cell(metric: dict) -> str:
        rms=metric["rmsDeg"]
        return f"{rms:.4f}deg n={metric['count']} unsupported={metric.get('unsupportedCount',0)}" if rms is not None else f"unmeasurable n={metric['count']} unsupported={metric.get('unsupportedCount',0)}"
    for result in [report["baseline"],report["metadataNormalized"]]:
        print(result["hypothesis"]["name"])
        for seam in ("left","right"):
            print("  validation",seam,cell(result["scores"]["validation"]["reference"][seam]))
    for seam in ("left","right"):
        eligible=[r for r in report["allCandidates"] if r["scores"]["training"]["reference"][seam]["count"]>=12 and not r["scores"]["training"]["reference"][seam].get("unsupportedCount",0)]
        ranked=sorted(eligible,key=lambda r:r["scores"]["training"]["reference"][seam]["rmsDeg"])
        if ranked:
            print("  per-frame relative pose mismatch:",[(f["time"],f.get("relativePoseMismatchDeg"),f["reference"][seam]["count"]) for f in ranked[0]["frames"]])
        print("Training-only ranking for",seam,"(not an application decision):")
        for result in ranked[:5]:
            print(" ",result["hypothesis"]["name"],"train",cell(result["scores"]["training"]["reference"][seam]),"heldout",cell(result["scores"]["validation"]["reference"][seam]))
    print("Acceptance:",json.dumps(report["acceptance"]))


def write_report(report: dict, source_report: Path, out: Path) -> None:
    out.mkdir(parents=True,exist_ok=True)
    def compact(result: dict | None) -> dict | None:
        return {key:value for key,value in result.items() if key!="referenceRows"} if result is not None else None
    summary={key:value for key,value in report.items() if key not in ("allCandidates","baseline","metadataNormalized","bestTrainingCandidate")}
    for key in ("baseline","metadataNormalized","bestTrainingCandidate"):
        summary[key]=compact(report[key])
    summary["hypothesisCount"]=len(report["allCandidates"])
    best=report["bestTrainingCandidate"]
    comparisons={}
    table=["| Seam | Common landmarks | Nominal RMS | Normalized metadata RMS | Best candidate RMS |",
           "| --- | ---: | ---: | ---: | ---: |"]
    if best is not None:
        for seam in ("left","right"):
            models=[report["baseline"],report["metadataNormalized"],best]
            maps=[{row["key"]:row for row in model["referenceRows"] if row["phase"]=="validation" and row["seam"]==seam and row["errorDeg"] is not None} for model in models]
            common=maps[0].keys() & maps[1].keys() & maps[2].keys()
            metrics=[stats([rows[key]["errorDeg"] for key in common]) for rows in maps]
            support={lens:sum(maps[0][key]["lens"]==lens for key in common) for lens in ("front","back")}
            times=sorted({maps[0][key]["time"] for key in common})
            comparisons[seam]={"nominal":metrics[0],"normalized":metrics[1],"candidate":metrics[2],"lensSupport":support,"times":times}
            values=[f"{m['rmsDeg']:.4f}°" if m["rmsDeg"] is not None else "unmeasurable" for m in metrics]
            table.append(f"| {seam.title()} | {len(common)} | "+" | ".join(values)+" |")
    summary["comparisonOnCommonLandmarks"]=comparisons
    ranked=sorted(report["allCandidates"],key=score_training)
    summary["topTrainingCandidates"]=[compact(r) for r in ranked[:10]] if not report.get("fixedCandidateSource") else []
    (out/"metrics.json").write_text(json.dumps(summary,indent=2,allow_nan=False))
    observations=source_report.parent/"correspondences.json"
    if observations.is_file():shutil.copyfile(observations,out/"landmarks.json")
    if report.get("manualMatchesSource"):
        shutil.copyfile(report["manualMatchesSource"],out/"reviewed-matches.json")
    name=best["hypothesis"]["name"] if best else "No eligible candidate"
    reasons="\n".join("- "+reason for reason in report["acceptance"]["reasons"]) or "- All numerical acceptance checks passed; this command never applies app changes."
    text=f"""# Clip 0640 projection-convention validation

Result: **{'NUMERICAL GATE PASSED' if report['acceptance']['passed'] else 'NOT APPLIED — ACCEPTANCE GATE FAILED'}**.
The application and clip presets were not changed by this read-only validation.

## Data and method

Original/reference paths and the metadata fingerprint are recorded in `metrics.json`.
Training times: {report['trainingTimes']} seconds.
Held-out validation times: {report['validationTimes']} seconds.
{len(report['allCandidates'])} explicit hypothesis entries were evaluated, including the nominal
and normalized-metadata controls.
{'The prior candidate was frozen by its recorded parameters and fingerprint; no candidate search or retuning occurred in this follow-up.' if report.get('fixedCandidateSource') else 'Hypotheses test polynomial scale, capture/calibration dimensions, axis scale, center/crop interpretations, and metadata Euler order/direction.'}
Coefficients were read from the originals and were not fitted to validation frames.

Bounded grayscale frames are contrast-normalized for RootSIFT matching. Affine
border-feature augmentation is {report.get('affineSeamFeatures',False)}. The detector
performs local affine feature measurements; no spherical panorama is rendered or
warped on the CPU. Mutual descriptor matching and a leave-one-out local affine
check reject isolated mismatches independently of calibration hypotheses.

Reference rigid pose is fitted per frame using non-seam landmarks. Evaluation
uses disjoint seam sectors within 20 degrees of the nominal camera-body seam
planes. These sectors move on screen with stabilization. Candidate selection
uses training-frame reference angular RMS only. The table below evaluates the
same supported landmarks under all three listed models. Unsupported inverse rays
are reported separately; they are never assigned a fabricated numerical error.
Pixel-center coordinates use `(OpenCV coordinate + 0.5) / dimension`.

## Measured held-out angular error

{chr(10).join(table)}

{'Frozen prior candidate' if report.get('fixedCandidateSource') else 'Best candidate selected on training frames'}: `{name}`.
Per-lens and per-frame support are in `comparisonOnCommonLandmarks` in `metrics.json`.
The comparison is against the rendered reference, not a direct Front/Back marker
RMS. Shared-reference source pairs were too sparse to serve as the primary metric.

## Acceptance decision

{reasons}

Acceptance requires at least a 10% RMS reduction at **both** seams, an improved
median without a worse 90th percentile, complete support for baseline landmarks,
at least six points from each lens per seam, and support on at least two held-out
frames per seam. A lower aggregate error alone does not satisfy this gate.

## Interpretation and limits

The promising candidate uses the polynomial in absolute capture-pixel units:
`P(a) = a * (p0 + a * (p1 + a * (p2 + a * p3)))`, with `a` in radians.
This differs from normalizing it to an assumed 0.453-width circle. The selected
candidate's exact center, scale and rotation assumptions are in `metrics.json`.
They are hypotheses; selecting the best training entry does not establish a
unique manufacturer convention. Closely related Euler orders/directions may be
indistinguishable at diagnostic resolution.

The first retained source/reference GPMF packet was byte-identical with matching
PTS/duration, corroborating the start timeline. This does not independently prove
identical subframe video selection. Audio checks suggested small encoder/track
latencies and did not justify changing source sync controls. The original factory
metadata remains in the source files; preprocessing was not used or rerun.

Reference footage may contain depth-dependent parallax warping and local blending.
Nearby cave surfaces therefore cannot by themselves establish a global optical
model. Stationary reference regions were chosen from contact sheets before the
final fit; the region manifest is `tools/calibration/data/0640-rois.json`.

## Audit and reproduction

- `metrics.json`: exact errors, support counts, training selection, acceptance
  reasons, source paths, metadata fingerprint, validator hash, observation hash.
- `landmarks.json`: measured pixel coordinates and the original metadata profile.
- `tools/calibration/README.md`: installation, unit tests and exact validation CLI.

This result supports further work on the absolute scale interpretation. It does
not authorize automatically enabling an unvalidated factory projection.
"""
    (out/"REPORT.md").write_text(text)


def merge_observations(documents: list[dict], fingerprint: str, times: list[float]) -> list[dict]:
    """Select held-out frames without silently replacing measurements or conventions."""
    frames = {}
    for document in documents:
        if document.get("schemaVersion") != 2 or document["profile"]["fingerprint"] != fingerprint:
            raise ValueError("Combined observations require schema 2 and the same metadata fingerprint")
        for item in document["frames"]:
            time = item["time"]
            if time not in times:
                continue
            if time in frames and frames[time] != item:
                raise ValueError(f"Conflicting observations at {time} seconds")
            frames[time] = item
    if set(frames) != set(times) or len(set(times)) != len(times):
        raise ValueError("Missing or duplicate requested observation times")
    return [frames[time] for time in times]


def main() -> None:
    if len(sys.argv)==3 and sys.argv[1]=="--review-sheets":
        path=Path(sys.argv[2]);items=json.loads(path.read_text())
        for time in sorted({item["time"] for item in items}):
            gray=cv2.imread(str(path.parent/f"front-{time:g}.jpg"),cv2.IMREAD_GRAYSCALE)
            ref=cv2.imread(str(path.parent/f"reference-{time:g}.jpg"),cv2.IMREAD_GRAYSCALE)
            if gray is None or ref is None:raise ValueError("Missing cached review frames")
            draw_review_sheets([item for item in items if item["time"]==time],gray,ref,time,path.parent)
        return
    if len(sys.argv) in (3,4) and sys.argv[1]=="--summarize":
        source=Path(sys.argv[2]); report=json.loads(source.read_text())
        summarize(report)
        if len(sys.argv)==4:write_report(report,source,Path(sys.argv[3]))
        return
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("front", "back", "reference", "out"):
        parser.add_argument("--"+name, type=Path, required=True)
    parser.add_argument("--sidecar", type=Path, default=Path("src-tauri/binaries/fusion-sidecar-aarch64-apple-darwin"))
    parser.add_argument("--ffmpeg", default="/opt/homebrew/bin/ffmpeg")
    parser.add_argument("--times", type=float, nargs="+", default=[0, 1, 3, 6, 12])
    parser.add_argument("--training-times", type=float, nargs="*", default=[0, 1])
    parser.add_argument("--fixed-candidate", type=Path, help="Prior metrics.json; freeze its selected hypothesis and skip candidate search")
    parser.add_argument("--review-suggestions", action="store_true", help="Create unapproved weak-seam Front/reference patch sheets without using a calibration model")
    parser.add_argument("--manual-matches", type=Path, help="Visually approved suggestion JSON; only approved entries are included")
    parser.add_argument("--reference-offset", type=float, default=0)
    parser.add_argument("--source-width", type=int, default=1352)
    parser.add_argument("--reference-width", type=int, default=1920)
    parser.add_argument("--ratio", type=float, default=0.68)
    parser.add_argument("--affine-seams", action="store_true", help="Augment distorted border-point descriptors with ASIFT (no spherical image rendering)")
    parser.add_argument("--observations", type=Path, help="Re-evaluate saved pixel correspondences without decoding footage again")
    parser.add_argument("--additional-observations", type=Path, nargs="+", default=[], help="Combine schema-2 observations, selecting only requested times and rejecting conflicting duplicates")
    parser.add_argument("--write-ray-fixtures", type=Path, help="Save bounded source-point inverse rays from the frozen candidate for cross-language regression tests")
    parser.add_argument("--audio-source", type=Path, help="Original ambisonic WAV for timeline cross-check")
    parser.add_argument("--audio-check", action="store_true", help="Compare first audio channels at the requested times and exit")
    parser.add_argument("--contact-sheet", action="store_true", help="Extract reference thumbnails for selecting stationary regions; no candidate evaluation")
    parser.add_argument("--roi-file", type=Path, help="JSON mapping timestamps to normalized stationary reference rectangles")
    parser.add_argument("--reference-rois", type=json.loads, default=[[0.50,0.30,1.0,0.60],[0.40,0.45,0.50,0.56]])
    args = parser.parse_args()
    if not 256 <= args.source_width <= 1920 or not 512 <= args.reference_width <= 3840:
        parser.error("Frame dimensions exceed diagnostic bounds")
    if not 0.4 <= args.ratio <= 0.75 or any(t<0 or not math.isfinite(t) for t in args.times):
        parser.error("Invalid time or descriptor ratio")
    if not args.fixed_candidate and not args.review_suggestions and not args.contact_sheet and not args.audio_check and not set(args.training_times)<set(args.times):
        parser.error("Training times must be a strict subset; held-out frames are required")
    args.out.mkdir(parents=True, exist_ok=True)
    args.frame_rois=json.loads(args.roi_file.read_text()) if args.roi_file else {}
    args.manual_matches_path=args.manual_matches
    args.manual_matches=json.loads(args.manual_matches.read_text()) if args.manual_matches else []
    if args.review_suggestions:
        cv2.setNumThreads(4);cv2.setRNGSeed(42)
        suggestions=[]
        for time in args.times:
            suggested=review_suggestions(args,time,args.out);suggestions.extend(suggested)
            print(json.dumps({"time":time,"unapprovedReviewSuggestions":len(suggested)}),flush=True)
        (args.out/"suggestions.json").write_text(json.dumps(suggestions,indent=2))
        return
    if args.audio_check:
        sources=[args.front,args.back]+([args.audio_source] if args.audio_source else [])
        rows=[audio_alignment(args.ffmpeg,file,args.reference,time) for time in args.times for file in sources]
        (args.out/"audio-alignment.json").write_text(json.dumps(rows,indent=2))
        print(json.dumps(rows,indent=2))
        return
    if args.contact_sheet:
        tiles=[]
        for time in args.times:
            gray=frame(args.ffmpeg,args.reference,time+args.reference_offset,960)
            cv2.imwrite(str(args.out/f"reference-{time:g}.jpg"),gray)
            tile=cv2.cvtColor(gray,cv2.COLOR_GRAY2BGR)
            cv2.putText(tile,f"Reference {time:g} s",(12,30),cv2.FONT_HERSHEY_SIMPLEX,.8,(0,255,255),2)
            tiles.append(tile)
        if len(tiles)%2: tiles.append(np.zeros_like(tiles[0]))
        cv2.imwrite(str(args.out/"contact-sheet.jpg"),np.vstack([np.hstack(tiles[i:i+2]) for i in range(0,len(tiles),2)]))
        print(args.out/"contact-sheet.jpg")
        return
    profile = json.loads(run([str(args.sidecar.resolve()), "--inspect-calibration", str(args.front)]))
    back_profile = json.loads(run([str(args.sidecar.resolve()), "--inspect-calibration", str(args.back)]))
    if not profile.get("available") or profile["fingerprint"] != back_profile.get("fingerprint"):
        raise ValueError("Missing or inconsistent factory calibration")
    cv2.setNumThreads(4)
    cv2.setRNGSeed(42)
    if args.observations:
        observed=json.loads(args.observations.read_text())
        if args.additional_observations:
            frames=merge_observations([observed]+[json.loads(path.read_text()) for path in args.additional_observations],profile["fingerprint"],args.times)
        elif observed["profile"]["fingerprint"]!=profile["fingerprint"] or [f["time"] for f in observed["frames"]]!=args.times:
            raise ValueError("Observation fingerprint/times do not match requested input")
        else:
            frames=observed["frames"]
        if observed.get("schemaVersion",1)<2:
            # Migration for this tool's earlier x/width observation schema.
            # Preserve measured keypoints; only correct their UV convention.
            for item in frames:
                for lens in item["lenses"]:
                    width=args.source_width
                    height=round(width/lens["aspect"])
                    lens["uv"]=(np.asarray(lens["uv"])+np.array([.5/width,.5/height])).tolist()
                    lens["imageSize"]=[width,height]
    else:
        frames = []
        for time in args.times:
            item = collect(args, time, args.out)
            frames.append(item)
            print(json.dumps({"time": time, "matches": [len(l["uv"]) for l in item["lenses"]], "referenceLinkedPairs": len(item["pairs"])}), flush=True)
    (args.out/"correspondences.json").write_text(json.dumps({"schemaVersion":2,"uvConvention":"OpenCV pixel-center to texture UV: (coordinate+0.5)/size","frames":frames,"profile":profile}, indent=2))
    fixed=json.loads(args.fixed_candidate.read_text()) if args.fixed_candidate else None
    if fixed and fixed["metadataFingerprint"]!=profile["fingerprint"]:
        raise ValueError("Frozen candidate metadata fingerprint mismatch")
    if args.write_ray_fixtures:
        if not fixed:raise ValueError("Ray fixtures require a frozen candidate")
        frozen=Hypothesis(**fixed["bestTrainingCandidate"]["hypothesis"])
        samples=[]
        for item in frames:
            for lens in item["lenses"]:
                uv=np.array(lens["uv"],float).reshape(-1,2)
                rays=lens_rays(uv,lens["back"],profile,frozen,lens["aspect"])
                valid=np.flatnonzero(np.isfinite(rays).all(axis=1))
                for index in valid[::max(1,len(valid)//4)][:4]:
                    samples.append({"time":item["time"],"back":lens["back"],"uvTopDown":uv[index].tolist(),"bodyRay":rays[index].tolist()})
        args.write_ray_fixtures.write_text(json.dumps({"hypothesis":dataclasses.asdict(frozen),"profile":profile,"samples":samples},indent=2))
    models=[Hypothesis("nominal","nominal"),Hypothesis("metadata_normalized","normalized_quartic"),Hypothesis(**fixed["bestTrainingCandidate"]["hypothesis"])] if fixed else hypotheses()
    results = [evaluate(frames, profile, h, set(args.training_times)) for h in models]
    baseline = results[0]
    eligible = sorted(results[1:], key=score_training)
    best = results[-1] if fixed else (eligible[0] if math.isfinite(score_training(eligible[0])) else None)
    gate = acceptance(best, baseline) if best is not None else {"passed":False,"reasons":["Insufficient reference training support at both seams"]}
    odd_domain = np.linspace(0,np.deg2rad(100),1001)
    report = {"sourceFiles":{"front":str(args.front),"back":str(args.back),"reference":str(args.reference)},
              "metadataFingerprint":profile["fingerprint"],"referenceOffsetSec":args.reference_offset,
              "fixedCandidateSource":str(args.fixed_candidate) if args.fixed_candidate else None,
              "fixedCandidateSha256":hashlib.sha256(args.fixed_candidate.read_bytes()).hexdigest() if args.fixed_candidate else None,
              "observationSources":[{"path":str(path),"sha256":hashlib.sha256(path.read_bytes()).hexdigest()} for path in ([args.observations] if args.observations else [])+args.additional_observations],
              "manualMatchesSource":str(args.manual_matches_path) if args.manual_matches_path else None,
              "trainingTimes":args.training_times,"validationTimes":[t for t in args.times if t not in args.training_times],
              "referenceRois":args.reference_rois,"descriptorRatio":args.ratio,"affineSeamFeatures":args.affine_seams,
              "method":"Mutual RootSIFT ratio matches with leave-one-out pixel-affine consistency filtering; no image reprojection. Training-only candidate selection by reference angular RMS at both seams; held-out time validation. Pose fits use non-seam landmarks only. Gate compares identical baseline-supported landmarks, requires both lenses and multiple validation frames at each seam. Direct shared-reference pairs are supplemental, not the primary error measure.",
              "validatorSha256":hashlib.sha256(Path(__file__).read_bytes()).hexdigest(),
              "observationSha256":hashlib.sha256((args.out/"correspondences.json").read_bytes()).hexdigest(),
              "oddPowerCandidateInvertible":bool(np.all(np.diff(poly(odd_domain,profile['front']['polynomial'],True))>0)),
              "applicationChanged":False,"baseline":baseline,"metadataNormalized":results[1],"bestTrainingCandidate":best,"acceptance":gate,
              "allCandidates":results}
    (args.out/"validation.json").write_text(json.dumps(report,indent=2,allow_nan=False))
    print(json.dumps({"bestTrainingCandidate":best["hypothesis"] if best else None,"acceptance":gate,"report":str(args.out/"validation.json")}),flush=True)


if __name__ == "__main__":
    main()
