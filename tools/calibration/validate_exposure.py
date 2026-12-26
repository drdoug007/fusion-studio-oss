#!/usr/bin/env python3
"""Read-only exposure comparison on matched original-lens features.

No panorama rendering: compare small native-image patches, using the frozen
metadata candidate only to reject false correspondences outside the overlap.
"""
import argparse
import json
import math
from pathlib import Path
import cv2
import numpy as np
from validate_projection import Hypothesis, angles, features, frame, lens_rays, matches, run


def exposure_error(front: np.ndarray, back: np.ndarray, front_gain: float, back_gain: float) -> dict:
    if not len(front):
        return {"count":0,"medianAbsLogRatio":None,"medianSignedLogRatio":None}
    difference=np.log(np.maximum(front*front_gain,1)/np.maximum(back*back_gain,1))
    return {"count":len(front),"medianAbsLogRatio":float(np.median(np.abs(difference))),
            "medianSignedLogRatio":float(np.median(difference)),
            "clippedFraction":float(np.mean((front*front_gain>=250)|(back*back_gain>=250)))}


def main() -> None:
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--front",type=Path,required=True)
    parser.add_argument("--back",type=Path,required=True)
    parser.add_argument("--frozen-fixture",type=Path,default=Path("tools/calibration/data/0640-absolute-rays.json"))
    parser.add_argument("--out",type=Path,required=True)
    parser.add_argument("--times",type=float,nargs="+",default=[0,60,180,260,350,400])
    parser.add_argument("--front-gain",type=float,default=.9)
    parser.add_argument("--back-gain",type=float,default=1.2)
    parser.add_argument("--ffmpeg",default="/opt/homebrew/bin/ffmpeg")
    parser.add_argument("--all-chapters",action="store_true",help="Resolve global times across the selected clip's matching numbered chapters")
    args=parser.parse_args()
    if any(not math.isfinite(t) or t<0 for t in args.times) or not all(math.isfinite(g) and .5<=g<=1.5 for g in [args.front_gain,args.back_gain]):
        parser.error("Invalid times or gains")
    fixture=json.loads(args.frozen_fixture.read_text());profile=fixture["profile"]
    hypothesis=Hypothesis(**fixture["hypothesis"])
    chapters=[(0.,args.front,args.back,float('inf'))]
    if args.all_chapters:
        clip=args.front.stem[-4:]
        fronts=[args.front]+sorted(args.front.parent.glob(f"GF[0-9][0-9]{clip}.MP4"))
        chapters=[];start=0.
        for front_file in fronts:
            back_file=args.back if front_file==args.front else args.back.parent/("GB"+front_file.name[2:])
            if not back_file.is_file():raise ValueError(f"Missing matching Back chapter: {back_file.name}")
            durations=[]
            for file in [front_file,back_file]:
                probe=json.loads(run([args.ffmpeg.replace('ffmpeg','ffprobe'),'-v','error','-select_streams','v:0','-show_entries','stream=duration','-of','json',str(file)]))
                durations.append(float(probe['streams'][0]['duration']))
                metadata=json.loads(run(['src-tauri/binaries/fusion-sidecar-aarch64-apple-darwin','--inspect-calibration',str(file)]))
                if metadata.get('fingerprint')!=profile['fingerprint']:raise ValueError('Chapter metadata differs from frozen candidate')
            if abs(durations[0]-durations[1])>.1:raise ValueError('Chapter durations disagree')
            duration=min(durations)
            chapters.append((start,front_file,back_file,duration));start+=duration
    cv2.setNumThreads(4);cv2.setRNGSeed(42)
    rows=[];observations=[]
    for time in args.times:
        chapter=next((chapter for chapter in chapters if chapter[0]<=time<chapter[0]+chapter[3]),None)
        if chapter is None:raise ValueError(f'Time outside matched clip: {time}')
        chapter_start,front_file,back_file,_=chapter
        images=[frame(args.ffmpeg,file,time-chapter_start,1352) for file in [front_file,back_file]]
        detected=[features(image,False,[],True) for image in images]
        linked=matches(detected[0][1],detected[1][1],.68,detected[0][0],detected[1][0])
        pixels=[np.array([detected[lens][0][pair[lens]].pt for pair in linked]).reshape(-1,2) for lens in [0,1]]
        rays=[lens_rays((pixel+.5)/np.array([image.shape[1],image.shape[0]]),bool(lens),profile,hypothesis,image.shape[1]/image.shape[0]) for lens,(pixel,image) in enumerate(zip(pixels,images))]
        errors=angles(*rays)
        values={seam:[[],[]] for seam in ["left","right"]};used=[]
        for i,error in enumerate(errors):
            if not np.isfinite(error) or error>1.5:continue
            # One physical location, not multiple SIFT orientation descriptors.
            if any(np.linalg.norm(pixels[0][i]-p)<5 for p in used):continue
            samples=[]
            for image,pixel in zip(images,[p[i] for p in pixels]):
                x,y=np.rint(pixel).astype(int)
                patch=image[max(0,y-3):y+4,max(0,x-3):x+4]
                samples.append(float(np.median(patch)))
            if not all(18<v<220 for v in samples):continue
            used.append(pixels[0][i])
            seam="left" if rays[0][i,0]<0 else "right"
            for lens in [0,1]:values[seam][lens].append(samples[lens])
            observations.append({"time":time,"seam":seam,"frontPixel":pixels[0][i].tolist(),"backPixel":pixels[1][i].tolist(),
                "frontPatchMedian":samples[0],"backPatchMedian":samples[1],"angularMismatchDeg":float(error)})
        for seam,(f,b) in values.items():
            before=exposure_error(np.array(f),np.array(b),1,1)
            after=exposure_error(np.array(f),np.array(b),args.front_gain,args.back_gain)
            row={"time":time,"chapterFront":front_file.name,"chapterTime":time-chapter_start,"seam":seam,"before":before,"after":after,
                 "supported":len(f)>=6,"improved":len(f)>=6 and after["medianAbsLogRatio"]<before["medianAbsLogRatio"]}
            rows.append(row);print(json.dumps(row),flush=True)
    report={"front":str(args.front),"back":str(args.back),"gains":{"front":args.front_gain,"back":args.back_gain},
            "metadataFingerprint":profile["fingerprint"],"rows":rows,"observations":observations,
            "note":"Original grayscale patch comparison, not live GPU visual validation. Nearby parallax, patch orientation and video transfer functions limit precision. Unsupported rows cannot establish improvement. No app settings changed."}
    args.out.parent.mkdir(parents=True,exist_ok=True)
    args.out.write_text(json.dumps(report,indent=2))


if __name__=="__main__":main()
