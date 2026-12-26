#!/usr/bin/env python3
"""Resolve planar-motion alternatives using independent Front/Back rotation agreement."""
import argparse
import hashlib
import json
from pathlib import Path
import cv2
import numpy as np
from scipy.optimize import least_squares
from scipy.spatial.transform import Rotation
from validate_projection import Hypothesis, lens_rays
from validate_bearing_motion import unit, apply_matrix, homography_fit, homography_error, rank_gyro, frozen_selection


def planar_candidates(a: np.ndarray, b: np.ndarray) -> dict:
    finite=np.isfinite(a).all(axis=1)&np.isfinite(b).all(axis=1)
    a=unit(a[finite]);b=unit(b[finite])
    if len(a)<60:raise ValueError('Fewer than 60 valid planar tracks')
    rng=np.random.default_rng(23);order=rng.permutation(len(a));held=order[::4];train=np.setdiff1d(order,held)
    aa,bb=a[train],b[train];threshold=np.deg2rad(.25);best=np.zeros(len(train),bool)
    for _ in range(500):
        indices=rng.choice(len(train),4,replace=False)
        keep=homography_error(aa,bb,homography_fit(aa[indices],bb[indices]))<threshold
        if keep.sum()>best.sum():best=keep
    if best.sum()<40:raise ValueError('Fewer than 40 planar training inliers')
    h=homography_fit(aa[best],bb[best])
    # Fix one matrix component, eliminating arbitrary projective scale.
    fixed=int(np.argmax(np.abs(h)));h=h/h.flat[fixed];free=np.delete(np.arange(9),fixed)
    def unpack(x):
        values=np.ones(9);values[free]=x
        return values.reshape(3,3)
    def residual(x):
        return np.cross(unit(apply_matrix(aa[best],unpack(x))),bb[best]).ravel()
    fit=least_squares(residual,h.ravel()[free],loss='soft_l1',f_scale=np.deg2rad(.1),max_nfev=100)
    h=unpack(fit.x)
    if np.median(np.sum(apply_matrix(aa[best],h)*bb[best],axis=1))<0:h=-h
    errors=homography_error(a,b,h);keep=errors[train]<threshold
    held_fraction=float(np.mean(errors[held]<threshold));reasons=[]
    if not fit.success:reasons.append('planar refinement did not converge')
    if keep.sum()<40 or held_fraction<.5 or np.sum(errors[held]<threshold)<12:reasons.append('insufficient planar train/holdout support')
    spread=np.linalg.svd(aa[keep]-np.mean(aa[keep],axis=0),compute_uv=False)
    if spread[1]/max(spread[0],1e-12)<.1:reasons.append('nearly collinear planar support')
    count,rotations,translations,normals=cv2.decomposeHomographyMat(h,np.eye(3))
    candidates=[]
    for index in range(count):
        r=rotations[index];t=translations[index].ravel();n=normals[index].ravel()
        if np.linalg.norm(t)<1e-7:
            positive=1.
        else:
            projection=np.sum(aa[keep]*n,axis=1)
            da=1/np.where(np.abs(projection)>1e-10,projection,np.nan)
            q=apply_matrix(aa[keep],r)*da[:,None]+t
            db=np.sum(q*bb[keep],axis=1)
            positive=float(np.mean((da>0)&(db>0)))
        if positive<.85:continue
        # Reinitialize from independent subsets; retain orientation branches rather
        # than hiding them by selecting a preferred solution using the gyro.
        stability=[]
        for _ in range(6):
            subset=rng.choice(np.flatnonzero(keep),max(16,int(keep.sum()*.7)),replace=False)
            hh=homography_fit(aa[subset],bb[subset])
            if np.median(np.sum(apply_matrix(aa[subset],hh)*bb[subset],axis=1))<0:hh=-hh
            _,rr,_,_=cv2.decomposeHomographyMat(hh,np.eye(3))
            stability.append(min(float(np.degrees((Rotation.from_matrix(r).inv()*Rotation.from_matrix(v)).magnitude())) for v in rr))
        if np.percentile(stability,95)>.5:continue
        candidates.append({'cameraDeltaMatrix':r.T.tolist(),'method':'planar_homography',
            'translationOverPlaneDistanceInSecondBody':t.tolist(),'planeNormalInFirstBody':n.tolist(),
            'positiveDepthFraction':positive,'rotationSubsetP95Deg':float(np.percentile(stability,95))})
    return {'supported':not reasons and bool(candidates),'reasons':reasons if candidates else reasons+['no stable positive-depth planar branches'],
        'trainingInliers':int(keep.sum()),'heldOutInlierFraction':held_fraction,
        'heldOutMedianDeg':float(np.degrees(np.median(errors[held]))),'candidates':candidates if not reasons else []}


def resolve_pair(front: list[dict], back: list[dict]) -> dict:
    pairs=[]
    for i,a in enumerate(front):
        for j,b in enumerate(back):
            qa=Rotation.from_matrix(a['cameraDeltaMatrix']);qb=Rotation.from_matrix(b['cameraDeltaMatrix'])
            error=float(np.degrees((qa.inv()*qb).magnitude()))
            if error<.5:pairs.append((error,i,j,Rotation.from_matrix([qa.as_matrix(),qb.as_matrix()]).mean()))
    if not pairs:return {'supported':False,'reason':'no cross-lens branch pair agrees within 0.5 degrees'}
    pairs.sort(key=lambda row:row[0]);chosen=pairs[0]
    spread=max(float(np.degrees((chosen[3].inv()*row[3]).magnitude())) for row in pairs)
    if spread>.25:return {'supported':False,'reason':'multiple distinct cross-lens rotation branches','branchSpreadDeg':spread}
    return {'supported':True,'front':chosen[1],'back':chosen[2],'disagreementDeg':chosen[0],
        'branchSpreadDeg':spread,'consistentPairs':len(pairs)}


def main() -> None:
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--tracks',type=Path,required=True);p.add_argument('--measurements',type=Path,required=True)
    p.add_argument('--telemetry',type=Path,required=True);p.add_argument('--out',type=Path,required=True)
    p.add_argument('--frozen-selection',type=Path,help='Preserve prior axes/timing without using this collection to re-rank them')
    args=p.parse_args();tracks=json.loads(args.tracks.read_text());measured=json.loads(args.measurements.read_text())
    if hashlib.sha256(args.tracks.read_bytes()).hexdigest()!=measured['sourceTracksSha256']:raise ValueError('Track provenance mismatch')
    doc=json.loads(Path('calibration-results/0640/landmarks.json').read_text())
    frozen=json.loads(Path('calibration-results/0640/metrics.json').read_text());h=Hypothesis(**frozen['bestTrainingCandidate']['hypothesis'])
    size=np.array(tracks['sourceFrameSize']);rows=[]
    for item in measured['intervals']:
        row={key:item[key] for key in ['start','end','training','baselineFrames','sourceTrackRow']};row['lenses']=[];alternatives=[]
        raw=tracks['observations'][item['sourceTrackRow']]
        for lens in item['lenses']:
            result={'back':lens['back'],'essential':lens['separated']}
            if lens['separated']['supported']:
                candidates=[dict(lens['separated'],method='nonplanar_essential')]
            else:
                source=next(l for l in raw['lenses'] if l['back']==lens['back'])
                a=lens_rays((np.asarray(source['pointsA'])+.5)/size,lens['back'],doc['profile'],h,size[0]/size[1])
                b=lens_rays((np.asarray(source['pointsB'])+.5)/size,lens['back'],doc['profile'],h,size[0]/size[1])
                try:result['planar']=planar_candidates(a,b)
                except ValueError as exc:result['planar']={'supported':False,'reasons':[str(exc)],'candidates':[]}
                candidates=result['planar']['candidates']
            alternatives.append(candidates);row['lenses'].append(result)
        choice=resolve_pair(*alternatives);row['resolution']=choice;row['supported']=choice['supported']
        for index,name in enumerate(['front','back']):
            row['lenses'][index]['separated']=alternatives[index][choice[name]] if choice['supported'] else {'supported':False}
        rows.append(row)
        print(json.dumps({'time':row['start'],'frames':row['baselineFrames'],'resolution':choice}),flush=True)
    if args.frozen_selection:ranking,support=frozen_selection(rows,args.frozen_selection)
    else:ranking,support=rank_gyro(rows,np.asarray(json.loads(args.telemetry.read_text())['gyro']))
    report={'sourceMeasurements':str(args.measurements),'intervals':rows,'gyroRanking':ranking,'gyroSupport':support,
        'productionChanged':False,'referenceGate':{'evaluated':False,'passed':False},
        'frozenSelectionSource':str(args.frozen_selection) if args.frozen_selection else None,
        'limits':'Cross-lens agreement selects planar branches and is not an independent score after that selection. Point holdout and subset stability do not replace temporal/reference validation. No metric translation is recovered.'}
    args.out.write_text(json.dumps(report,indent=2,allow_nan=False))
    print(json.dumps({'gyroSupport':support,'top':ranking[:3],'applied':False}),flush=True)


if __name__=='__main__':main()
