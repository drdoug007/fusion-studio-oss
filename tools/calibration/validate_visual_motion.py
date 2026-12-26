#!/usr/bin/env python3
"""Read-only short-interval visual/gyro rotation validation; no image reprojection."""
import argparse
import itertools
import json
from fractions import Fraction
from pathlib import Path
import cv2
import numpy as np
from scipy.spatial.transform import Rotation
from validate_projection import Hypothesis, frame, lens_rays, fit_rotation, angles, transform_points, run


def frame_interval(time, fps, count):
    index=round(time*fps)
    return index/fps,(index+count)/fps,index


def rotation_fit(source, target, threshold=.35):
    valid=np.isfinite(source).all(axis=1)&np.isfinite(target).all(axis=1)
    source,target=source[valid],target[valid]
    if len(source)<16:raise ValueError('Fewer than 16 valid tracks')
    rng=np.random.default_rng(42);best=np.zeros(len(source),bool)
    for _ in range(300):
        indices=rng.choice(len(source),3,replace=False)
        r=fit_rotation(source[indices],target[indices])
        keep=angles(transform_points(source,r),target)<threshold
        if keep.sum()>best.sum():best=keep
    for _ in range(3):
        if best.sum()<16:raise ValueError('Insufficient rigid-motion consensus')
        r=fit_rotation(source[best],target[best]);best=angles(transform_points(source,r),target)<threshold
    if best.sum()<16:raise ValueError('Insufficient refined consensus')
    full_mask=np.zeros(len(valid),bool);full_mask[valid]=best
    full_errors=np.full(len(valid),np.nan);full_errors[valid]=angles(transform_points(source,r),target)
    return r,full_mask,full_errors


def integrate(gyro, start, end, axes, step=.005):
    """Body-to-world relative rotation: right-multiply body angular increments."""
    if start<gyro[0,0] or end>gyro[-1,0] or end<=start:raise ValueError('Gyro interval outside samples')
    n=int(np.ceil((end-start)/step));dt=(end-start)/n
    times=start+(np.arange(n)+.5)*dt
    raw=np.column_stack([np.interp(times,gyro[:,0],gyro[:,i]) for i in [1,2,3]])
    maps=np.asarray(axes);q=Rotation.identity(len(maps))
    for value in raw:
        rates=value[np.abs(maps)-1]*np.sign(maps)
        q=q*Rotation.from_rotvec(rates*dt)
    return q


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--front',type=Path,required=True);p.add_argument('--back',type=Path,required=True)
    p.add_argument('--telemetry',type=Path,required=True);p.add_argument('--out',type=Path,required=True)
    p.add_argument('--ffmpeg',default='/opt/homebrew/bin/ffmpeg')
    p.add_argument('--interval-frames',type=int,default=15)
    p.add_argument('--reuse-measurements',action='store_true',help='Re-score saved tracks without decoding frames')
    args=p.parse_args();args.out.mkdir(parents=True,exist_ok=True)
    if args.interval_frames<1:p.error('--interval-frames must be positive')
    rates=[]
    for file in [args.front,args.back]:
        probe=json.loads(run([args.ffmpeg.replace('ffmpeg','ffprobe'),'-v','error','-select_streams','v:0',
            '-show_entries','stream=avg_frame_rate','-of','json',str(file)]))
        rates.append(float(Fraction(probe['streams'][0]['avg_frame_rate'])))
    if rates[0]!=rates[1] or rates[0]<=0:raise ValueError('Matching positive source frame rates required')
    doc=json.loads(Path('calibration-results/0640/landmarks.json').read_text())
    extra=json.loads(Path('calibration-results/0640-fixed/landmarks.json').read_text())
    h=Hypothesis(**json.loads(Path('calibration-results/0640/metrics.json').read_text())['bestTrainingCandidate']['hypothesis'])
    gyro=np.asarray(json.loads(args.telemetry.read_text())['gyro']);observations=[];rejected=[]
    if args.reuse_measurements:
        previous=json.loads((args.out/'measurements.json').read_text())
        if previous['frameRate']!=rates[0] or previous['intervalFrames']!=args.interval_frames:
            raise ValueError('Saved frame interval differs from requested interval')
        observations=previous['observations'];rejected=previous['rejected']
        # Migrate early masks that omitted uninvertible points from the index space.
        for row in observations:
            for lens in row['lenses']:
                if len(lens['inlierMask'])==len(lens['pointsA']):continue
                size=np.array([1352,round(1352*2624/2704)])
                a=lens_rays((np.array(lens['pointsA'])+.5)/size,lens['back'],doc['profile'],h,size[0]/size[1])
                b=lens_rays((np.array(lens['pointsB'])+.5)/size,lens['back'],doc['profile'],h,size[0]/size[1])
                valid=np.isfinite(a).all(axis=1)&np.isfinite(b).all(axis=1)
                if valid.sum()!=len(lens['inlierMask']):raise ValueError('Saved point mask cannot be migrated')
                expanded=np.zeros(len(valid),bool);expanded[valid]=lens['inlierMask'];lens['inlierMask']=expanded.tolist()
    for time in ([] if args.reuse_measurements else [0,30,180,330,375]):
        item=next(f for f in doc['frames']+extra['frames'] if f['time']==time)
        for offset in [0,.5,1]:
            start,end,index=frame_interval(time+offset,rates[0],args.interval_frames);lenses=[]
            for back,file in [(False,args.front),(True,args.back)]:
                try:
                    a=frame(args.ffmpeg,file,start,1352);b=frame(args.ffmpeg,file,end,1352)
                    height,width=a.shape;mask=np.zeros_like(a)
                    # Restrict to previously reference-matched scene regions, not water-wide features.
                    lens=next(l for l in item['lenses'] if l['back']==back)
                    for uv in lens['uv']:
                        cv2.circle(mask,(round(uv[0]*width-.5),round(uv[1]*height-.5)),45,255,-1)
                    points=cv2.goodFeaturesToTrack(a,1000,.015,8,mask=mask)
                    if points is None:raise ValueError('No corners')
                    forward,ok,_=cv2.calcOpticalFlowPyrLK(a,b,points,None,winSize=(31,31),maxLevel=4)
                    reverse,rok,_=cv2.calcOpticalFlowPyrLK(b,a,forward,None,winSize=(31,31),maxLevel=4)
                    good=(ok.ravel()>0)&(rok.ravel()>0)&(np.linalg.norm(reverse-points,axis=2).ravel()<.6)
                    x=points[good,0];y=forward[good,0]
                    ra=lens_rays((x+.5)/[width,height],back,doc['profile'],h,width/height)
                    rb=lens_rays((y+.5)/[width,height],back,doc['profile'],h,width/height)
                    r,inliers,error=rotation_fit(ra,rb)
                    # Row ray_a @ r = ray_b; this same matrix is body orientation delta.
                    lenses.append({'back':back,'matrix':r.tolist(),'inliers':int(inliers.sum()),
                        'tracks':len(ra),'rmsDeg':float(np.sqrt(np.mean(error[inliers]**2))),
                        'pointsA':x.tolist(),'pointsB':y.tolist(),'inlierMask':inliers.tolist()})
                except ValueError as exc:rejected.append({'time':start,'back':back,'reason':str(exc)})
            if len(lenses)!=2:continue
            disagreement=float(np.degrees((Rotation.from_matrix(lenses[0]['matrix']).inv()*Rotation.from_matrix(lenses[1]['matrix'])).magnitude()))
            row={'start':start,'end':end,'startFrame':index,'training':time in [0,30,330], 'lenses':lenses,'lensDisagreementDeg':disagreement}
            row['supported']=disagreement<.5 and start>.2
            observations.append(row)
    axes=list(itertools.chain.from_iterable(([a*s,b*t,c*u] for s,t,u in itertools.product([-1,1],repeat=3)) for a,b,c in itertools.permutations([1,2,3])))
    ranked=[];diagnostic=[]
    for shift in np.arange(-.2,.201,.02):
        errors=[[] for _ in axes];validation=[[] for _ in axes]
        for row in observations:
            if not row['supported'] or row['start']+shift<gyro[0,0]:continue
            predicted=integrate(gyro,row['start']+shift,row['end']+shift,axes)
            # Compare both independently fitted lenses, not a pooled consensus.
            for lens in row['lenses']:
                err=np.degrees((predicted.inv()*Rotation.from_matrix(lens['matrix'])).magnitude())
                for i,value in enumerate(err):(errors if row['training'] else validation)[i].append(float(value))
        for i,mapping in enumerate(axes):
            # Require equal temporal support across all searched offsets.
            if not errors[i] or not validation[i]:continue
            result={'axes':mapping,'gyroTimeShiftSec':round(float(shift),5),
                'trainingRmsDeg':float(np.sqrt(np.mean(np.square(errors[i])))),
                'validationRmsDeg':float(np.sqrt(np.mean(np.square(validation[i])))),
                'trainingErrorsDeg':errors[i],'validationErrorsDeg':validation[i]}
            diagnostic.append(result)
            if len(errors[i])>=12 and len(validation[i])>=8:ranked.append(result)
    ranked.sort(key=lambda r:r['trainingRmsDeg'])
    diagnostic.sort(key=lambda r:r['trainingRmsDeg'])
    report={'observations':observations,'rejected':rejected,'ranking':ranked,'productionChanged':False,
        'frameRate':rates[0],'intervalFrames':args.interval_frames,
        'selectionSupported':bool(ranked),
        'insufficientSupportDiagnostics':diagnostic if not ranked else [],
        'legacyZeroShift':next((r for r in diagnostic if r['axes']==[2,1,3] and r['gyroTimeShiftSec']==0),None),
        'limits':'Local rigid-flow consensus is not proof of distant static structure. Lens agreement screens parallax/moving features. No full-reference orientation acceptance is implied. Time shift is added to media times when sampling legacy gyro timestamps. Initial zero-time interval omitted from every fit to ensure equal shift support.'}
    (args.out/'measurements.json').write_text(json.dumps(report,indent=2))
    print(json.dumps({'intervals':len(observations),'supported':sum(r['supported'] for r in observations),'rejected':rejected,'top':ranked[:5]},indent=2))


if __name__=='__main__':main()
