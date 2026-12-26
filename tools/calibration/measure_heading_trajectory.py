#!/usr/bin/env python3
"""Read-only source-to-reference orientation trajectory with frozen checkpoints."""
import argparse
import json
from pathlib import Path
import cv2
import numpy as np
from scipy.spatial.transform import Rotation
from validate_projection import Hypothesis, collect, lens_rays, reference_rays, robust_rotation, fit_rotation, transform_points, angles
from validate_motion_conventions import optical_poses, reference_acceptance, validate_frozen_bias


DEFAULT_TIMES=[0,10,20,30,45,60,90,120,150,180,210,240,260,300,330,350,375,400]


def fit_pose(body: np.ndarray, world: np.ndarray, labels: np.ndarray) -> dict:
    valid=np.isfinite(body).all(axis=1)&np.isfinite(world).all(axis=1)
    body,world,labels=body[valid],world[valid],labels[valid]
    rng=np.random.default_rng(38);train=np.zeros(len(body),bool);held=np.zeros(len(body),bool)
    for back in [False,True]:
        indices=rng.permutation(np.flatnonzero(labels==back))
        held[indices[::4]]=True;train[indices[1::4]]=True
        train[indices[2::4]]=True;train[indices[3::4]]=True
    counts=[int(np.sum(train&(labels==back))) for back in [False,True]]
    if min(counts)<12:raise ValueError('Fewer than 12 training landmarks per lens')
    row=robust_rotation(body[train],world[train])
    if row is None:raise ValueError('No common pose consensus')
    for _ in range(3):
        error=angles(transform_points(body,row),world)
        inliers=train&(error<.8)
        if min(np.sum(inliers&(labels==b)) for b in [False,True])<12:raise ValueError('Common pose lacks balanced lens support')
        row=fit_rotation(body[inliers],world[inliers])
    error=angles(transform_points(body,row),world);independent=[]
    for back in [False,True]:
        mask=train&(labels==back)
        r=robust_rotation(body[mask],world[mask])
        if r is None:raise ValueError('Independent lens pose unavailable')
        independent.append(Rotation.from_matrix(r.T))
    disagreement=float(np.degrees((independent[0].inv()*independent[1]).magnitude()))
    held_error=error[held];p90=float(np.percentile(held_error,90));reasons=[]
    if disagreement>1:reasons.append('independent lens poses disagree by more than 1 degree')
    if p90>1:reasons.append('held-out landmark P90 exceeds 1 degree')
    return {'supported':not reasons,'reasons':reasons,'bodyToReferenceMatrix':row.T.tolist(),
        'landmarkCount':len(body),'trainingInliers':int(np.sum(train&(error<.8))),
        'heldOutCount':int(held.sum()),'heldOutP90Deg':p90,'lensPoseDisagreementDeg':disagreement}


def trajectory(poses: dict[float,np.ndarray], motion: dict) -> dict:
    if len(motion['candidates'])!=1:raise ValueError('Exactly one frozen motion candidate is required')
    samples={float(s['requestedTime']):s for s in motion['candidates'][0]['samples']}
    def orientation(t: float) -> Rotation:
        w,x,y,z=samples[t]['wxyz'];return Rotation.from_quat([x,y,z,w])
    if 0 not in poses or 0 not in samples:raise ValueError('Time-zero heading anchor is required')
    delta=poses[0]@orientation(0).as_matrix().T
    initial=float(np.arctan2(delta[0,2]-delta[2,0],delta[0,0]+delta[2,2]))
    align=Rotation.from_euler('y',initial).as_matrix();rows=[]
    for time,truth in sorted(poses.items()):
        if time not in samples:raise ValueError(f'Missing gyro orientation at {time}')
        predicted=align@orientation(time).as_matrix();delta=truth@predicted.T
        a=delta[0,2]-delta[2,0];b=delta[0,0]+delta[2,2]
        rows.append({'time':time,'sampleTime':samples[time]['sampleTime'],
            'headingResidualDeg':float(np.degrees(np.arctan2(a,b))) if np.hypot(a,b)>1e-8 else None,
            'upErrorDeg':float(np.degrees(np.arccos(np.clip(np.dot(truth.T@np.array([0.,1.,0.]),predicted.T@np.array([0.,1.,0.])),-1,1)))),
            'orientationErrorDeg':float(np.degrees(Rotation.from_matrix(truth.T@predicted).magnitude()))})
    return {'initialHeadingAlignmentDeg':float(np.degrees(initial)),'frames':rows}


def main() -> None:
    p=argparse.ArgumentParser(description=__doc__)
    for key in ['front','back','reference','out','work-dir']:p.add_argument('--'+key,type=Path,required=True)
    p.add_argument('--legacy-motion',type=Path);p.add_argument('--candidate-motion',type=Path)
    p.add_argument('--selection',type=Path,default=Path('calibration-results/0640-motion-baselines-expanded/resolved.json'))
    p.add_argument('--bias-report',type=Path,help='Independent local bias estimate, required for nonzero diagnostic bias')
    p.add_argument('--observations',type=Path,help='Reuse an existing optical observation set without changing that file')
    p.add_argument('--collect-only',action='store_true');p.add_argument('--times',nargs='+',type=float,default=DEFAULT_TIMES)
    p.add_argument('--ffmpeg',default='/opt/homebrew/bin/ffmpeg')
    args=p.parse_args()
    if not args.collect_only and (not args.legacy_motion or not args.candidate_motion):p.error('Both motion dumps are required for comparison')
    args.out.mkdir(parents=True,exist_ok=True);args.work_dir.mkdir(parents=True,exist_ok=True)
    primary=json.loads(Path('calibration-results/0640/landmarks.json').read_text())
    extra=json.loads(Path('calibration-results/0640-fixed/landmarks.json').read_text())
    frozen=json.loads(Path('calibration-results/0640/metrics.json').read_text());h=Hypothesis(**frozen['bestTrainingCandidate']['hypothesis'])
    saved=args.out/'observations.json'
    cached=args.observations or saved
    previous=json.loads(cached.read_text()) if cached.exists() else {'frames':[],'metadataFingerprint':frozen['metadataFingerprint']}
    if previous['metadataFingerprint']!=frozen['metadataFingerprint']:raise ValueError('Observation metadata mismatch')
    frames={float(f['time']):f for f in previous['frames']}
    for item in primary['frames']+extra['frames']:frames.setdefault(float(item['time']),item)
    args.reference_width=1920;args.source_width=1352;args.reference_offset=0
    args.reference_rois=[[0,.05,1,.95]];args.frame_rois={};args.affine_seams=True;args.ratio=.68;args.manual_matches=[]
    cv2.setNumThreads(4);cv2.setRNGSeed(42)
    for time in sorted(set(args.times)):
        if time not in frames:
            frames[time]=collect(args,time,args.work_dir)
            print(json.dumps({'collectedTime':time,'landmarks':[len(l['uv']) for l in frames[time]['lenses']]}),flush=True)
        # Checkpoint each time so slow feature matching need not be repeated.
        saved.write_text(json.dumps({'frames':[frames[t] for t in sorted(frames) if t in args.times],
            'metadataFingerprint':frozen['metadataFingerprint']},separators=(',',':'),allow_nan=False))
    frozen_poses=optical_poses();poses={};support=[]
    for time in sorted(set(args.times)):
        item=frames[time];body=[];world=[];labels=[]
        for lens in item['lenses']:
            body.extend(lens_rays(np.asarray(lens['uv']).reshape(-1,2),lens['back'],primary['profile'],h,lens['aspect']))
            world.extend(reference_rays(np.asarray(lens['reference']).reshape(-1,2),*item['referenceSize']))
            labels.extend([lens['back']]*len(lens['uv']))
        try:quality=fit_pose(np.asarray(body),np.asarray(world),np.asarray(labels))
        except ValueError as exc:quality={'supported':False,'reasons':[str(exc)]}
        if time in frozen_poses:
            poses[time]=frozen_poses[time];quality['poseSource']='unchanged frozen reference pose'
        elif quality['supported']:
            poses[time]=np.asarray(quality['bodyToReferenceMatrix']);quality['poseSource']='new held-out-checked optical measurement'
        quality['time']=time;support.append(quality)
    (args.out/'pose-support.json').write_text(json.dumps(support,indent=2,allow_nan=False))
    if args.collect_only:
        print(json.dumps({'supportedTimes':sorted(poses),'rejectedTimes':[q['time'] for q in support if q['time'] not in poses]}));return
    legacy_motion=json.loads(args.legacy_motion.read_text());candidate_motion=json.loads(args.candidate_motion.read_text())
    chosen=json.loads(args.selection.read_text())['gyroRanking'][0]
    if legacy_motion['candidates'][0]['axes']!=[2,1,3] or legacy_motion['accelerometerAxes']!=[2,1,3] or legacy_motion['gyroTimeShiftSec']!=0:
        raise ValueError('Legacy dump is not the unchanged production convention')
    if candidate_motion['candidates'][0]['axes']!=chosen['axes'] or abs(candidate_motion['gyroTimeShiftSec']-chosen['gyroTimeShiftSec'])>1e-8:
        raise ValueError('Candidate differs from the frozen independent visual-motion selection')
    validate_frozen_bias(legacy_motion,{'axes':[2,1,3],'gyroTimeShiftSec':0})
    actual_bias=validate_frozen_bias(candidate_motion,chosen,json.loads(args.bias_report.read_text()) if args.bias_report else None)
    legacy=trajectory(poses,legacy_motion);candidate=trajectory(poses,candidate_motion)
    before=[r for r in legacy['frames'] if r['time'] in [0,180,375]];after=[r for r in candidate['frames'] if r['time'] in [0,180,375]]
    report={'metadataFingerprint':frozen['metadataFingerprint'],'requestedTimes':args.times,'poseSupport':support,
        'legacy':legacy,'candidate':candidate,'acceptance':reference_acceptance(before,after),'productionChanged':False,
        'configuration':{'selectionSource':str(args.selection),'gyroAxes':chosen['axes'],
            'gyroTimeShiftSec':chosen['gyroTimeShiftSec'],'accelerometerAxes':candidate_motion['accelerometerAxes'],
            'rawGyroBiasRadSec':actual_bias.tolist(),'biasReport':str(args.bias_report) if args.bias_report else None,
            'observationsSource':str(cached)},
        'limits':'Only one initial yaw alignment per trajectory. No reference-based model reselection or per-frame correction. Heading is wrapped ±180 degrees; gaps can hide multiple turns. Point holdout is not temporal independence. Frozen reference poses are unchanged, even if the new quality screen is stricter.'}
    (args.out/'trajectory.json').write_text(json.dumps(report,indent=2,allow_nan=False))
    import matplotlib
    matplotlib.use('Agg')
    from matplotlib import pyplot as plt
    fig,axes=plt.subplots(3,1,figsize=(11,9),sharex=True)
    for name,color in [('legacy','tab:gray'),('candidate','tab:blue')]:
        rows=report[name]['frames'];times=[r['time'] for r in rows]
        for ax,key,label in zip(axes,['headingResidualDeg','upErrorDeg','orientationErrorDeg'],['Wrapped heading residual (°)','Horizon / up error (°)','Full orientation error (°)']):
            xx=[];yy=[];previous_value=None
            for time,value in zip(times,[r[key] for r in rows]):
                if key=='headingResidualDeg' and value is not None and previous_value is not None and abs(value-previous_value)>180:
                    xx.append(np.nan);yy.append(np.nan)
                xx.append(time);yy.append(value);previous_value=value
            ax.plot(xx,yy,'o-',label=name,color=color,linewidth=1,markersize=4)
            ax.set_ylabel(label);ax.grid(alpha=.3)
    axes[0].legend();axes[-1].set_xlabel('Media time (s)')
    fig.suptitle('0640: orientation relative to Fusion Studio — one initial heading alignment')
    fig.tight_layout();fig.savefig(args.out/'trajectory.png',dpi=150);fig.savefig(args.out/'trajectory.svg');plt.close(fig)
    print(json.dumps({'candidateFrames':candidate['frames'],'acceptance':report['acceptance']},indent=2))


if __name__=='__main__':main()
