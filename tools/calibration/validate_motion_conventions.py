#!/usr/bin/env python3
"""Select gyro convention from IMU kinematics, then evaluate fixed reference poses.

No images are rendered, no lens/color values are changed, and reference errors
do not select the convention. The first 90 seconds of IMU data rank mappings.
"""
import argparse
import json
from pathlib import Path
import numpy as np
from scipy import signal
from scipy.spatial.transform import Rotation
from validate_projection import Hypothesis, lens_rays, reference_rays, robust_rotation


def kinematic_scores(gyro: np.ndarray, accel: np.ndarray, candidates: list[dict], accel_axes: list[int]) -> list[dict]:
    t=np.arange(max(gyro[0,0],accel[0,0])+1,min(90,gyro[-1,0],accel[-1,0])-1,.01)
    if len(t)<1000:raise ValueError('Insufficient IMU convention-selection interval')
    g=np.column_stack([np.interp(t,gyro[:,0],gyro[:,i]) for i in [1,2,3]])
    a=np.column_stack([np.interp(t,accel[:,0],accel[:,abs(i)])*np.sign(i) for i in accel_axes])
    norm=np.linalg.norm(a,axis=1)
    sos=signal.butter(3,1,fs=100,output='sos')
    a=signal.sosfiltfilt(sos,a,axis=0);a/=np.linalg.norm(a,axis=1)[:,None]
    derivative=np.gradient(a,.01,axis=0)
    g=signal.sosfiltfilt(sos,g,axis=0)
    valid=(np.abs(norm-9.80665)<1.2)&(np.linalg.norm(g,axis=1)<1.5)
    valid[:100]=False;valid[-100:]=False
    if valid.sum()<500:raise ValueError('Insufficient low-acceleration motion support')
    rows=[]
    for candidate in candidates:
        axes=np.array(candidate['axes']);w=g[:,np.abs(axes)-1]*np.sign(axes)
        # A fixed world-up direction changes in the rotating body frame as -w×a.
        residual=np.linalg.norm(derivative+np.cross(w,a),axis=1)[valid]
        rows.append({'axes':axes.tolist(),'medianResidualRadSec':float(np.median(residual)),
                     'trimmedRmsRadSec':float(np.sqrt(np.mean(np.sort(residual)[:int(len(residual)*.8)]**2))),
                     'sampleCount':int(valid.sum())})
    return sorted(rows,key=lambda row:row['trimmedRmsRadSec'])


def optical_poses() -> dict[float,np.ndarray]:
    primary=json.loads(Path('calibration-results/0640/landmarks.json').read_text())
    extra=json.loads(Path('calibration-results/0640-fixed/landmarks.json').read_text())
    frozen=json.loads(Path('calibration-results/0640/metrics.json').read_text())
    hypothesis=Hypothesis(**frozen['bestTrainingCandidate']['hypothesis'])
    profile=primary['profile'];poses={}
    for item in primary['frames']+extra['frames']:
        time=item['time']
        if time not in [0,30,180,330,375] or time in poses:continue
        body=[];world=[]
        for lens in item['lenses']:
            body.extend(lens_rays(np.array(lens['uv']),lens['back'],profile,hypothesis,lens['aspect']))
            world.extend(reference_rays(np.array(lens['reference']),*item['referenceSize']))
        row_rotation=robust_rotation(np.array(body),np.array(world))
        if row_rotation is None:raise ValueError('Insufficient optical pose support')
        poses[time]=row_rotation.T
    if set(poses)!={0,30,180,330,375}:raise ValueError('Missing reference poses')
    return poses


def reference_errors(candidate: dict, poses: dict) -> dict:
    def matrix(sample: dict) -> np.ndarray:
        w,x,y,z=sample['wxyz'];return Rotation.from_quat([x,y,z,w]).as_matrix()
    samples={s['requestedTime']:s for s in candidate['samples']}
    delta=poses[0]@matrix(samples[0]).T
    heading=np.arctan2(delta[0,2]-delta[2,0],delta[0,0]+delta[2,2])
    align=Rotation.from_euler('y',heading).as_matrix()
    rows=[]
    for time,truth in sorted(poses.items()):
        if time not in [0,180,375]:continue
        predicted=matrix(samples[time]);up=truth.T@np.array([0.,1.,0.])
        delta=truth@(align@predicted).T
        rows.append({'time':time,'sampleTime':samples[time]['sampleTime'],
            'upErrorDeg':float(np.degrees(np.arccos(np.clip((predicted@up)[1],-1,1)))),
            'headingResidualDeg':float(np.degrees(np.arctan2(delta[0,2]-delta[2,0],delta[0,0]+delta[2,2]))),
            'orientationErrorDeg':float(np.degrees(Rotation.from_matrix(truth.T@align@predicted).magnitude()))})
    return {'axes':candidate['axes'],'initialHeadingAlignmentDeg':float(np.degrees(heading)),'frames':rows}


def reference_acceptance(before: list[dict], after: list[dict]) -> dict:
    expected={0,180,375}
    old={row['time']:row for row in before};new={row['time']:row for row in after}
    if set(old)!=expected or set(new)!=expected or len(before)!=3 or len(after)!=3:
        return {'passed':False,'reason':'Exactly the frozen 0/180/375 s checkpoints are required','frames':[]}
    rows=[{'time':t,'oldOrientationDeg':old[t]['orientationErrorDeg'],'newOrientationDeg':new[t]['orientationErrorDeg'],
        'oldUpDeg':old[t]['upErrorDeg'],'newUpDeg':new[t]['upErrorDeg']} for t in sorted(expected)]
    passed=all(np.isfinite(row['oldOrientationDeg']) and np.isfinite(row['newOrientationDeg']) and
        row['newOrientationDeg']<row['oldOrientationDeg'] for row in rows)
    return {'passed':bool(passed),'criterion':'Lower full orientation error at every frozen checkpoint after one time-zero heading alignment; tilt-only improvement is insufficient.','frames':rows}


def validate_frozen_bias(motion: dict, chosen: dict, bias_report: dict | None=None) -> np.ndarray:
    actual=np.asarray(motion.get('rawGyroBiasRadSec',[0,0,0]),dtype=float)
    if actual.shape!=(3,) or not np.isfinite(actual).all() or np.any(np.abs(actual)>.05):
        raise ValueError('Invalid diagnostic gyro bias')
    if bias_report is not None:
        if not bias_report['locallySupported'] or bias_report['selectedAxes']!=chosen['axes'] or abs(bias_report['gyroTimeShiftSec']-chosen['gyroTimeShiftSec'])>1e-8:
            raise ValueError('Bias is unsupported or differs from frozen axes/timing')
        expected=np.asarray(bias_report['rawBiasRadSec'])
        if expected.shape!=(3,) or not np.allclose(actual,expected,rtol=0,atol=1e-10):
            raise ValueError('Diagnostic bias differs from independent source-motion estimate')
    elif np.any(actual!=0):raise ValueError('Nonzero bias requires an independently supported bias report')
    return actual


def main() -> None:
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('motion',type=Path);parser.add_argument('out',type=Path)
    parser.add_argument('--baseline-report',type=Path,help='Legacy-accel report for comparison against the unchanged production convention')
    parser.add_argument('--selection',type=Path,help='Evaluate only the independently selected visual-motion candidate, without reselecting from reference scores')
    parser.add_argument('--bias-report',type=Path,help='Require a locally supported, frozen source-motion bias estimate matching this diagnostic dump')
    args=parser.parse_args();motion=json.loads(args.motion.read_text())
    if args.selection:
        selection=json.loads(args.selection.read_text())
        if not selection['gyroRanking']:raise ValueError('Visual motion did not support a candidate')
        chosen=selection['gyroRanking'][0]
        if abs(motion.get('gyroTimeShiftSec',0)-chosen['gyroTimeShiftSec'])>1e-8:raise ValueError('Candidate gyro timing differs from visual selection')
        candidate=next(c for c in motion['candidates'] if c['axes']==chosen['axes'])
        actual_bias=validate_frozen_bias(motion,chosen,json.loads(args.bias_report.read_text()) if args.bias_report else None)
        baseline_path=args.baseline_report or Path('calibration-results/0640-motion/legacy.json')
        baseline=json.loads(baseline_path.read_text())
        if baseline['accelerometerAxesUsed']!=[2,1,3]:raise ValueError('Baseline is not the unchanged production convention')
        comparison=reference_errors(candidate,optical_poses())
        gate=reference_acceptance(baseline['referenceComparisons']['legacy']['frames'],comparison['frames'])
        report={'selectionSource':str(args.selection),'selectedFromLocalMotion':chosen,
            'accelerometerAxesUsed':motion['accelerometerAxes'],'referenceComparison':comparison,'acceptance':gate,
            'gyroTimeShiftSec':motion.get('gyroTimeShiftSec',0),'baselineSource':str(baseline_path),'productionChanged':False,
            'rawGyroBiasRadSec':actual_bias.tolist(),'biasReport':str(args.bias_report) if args.bias_report else None,
            'limits':'No reference-based candidate reselection. Negative sampling shift leaves the first shifted gyro sample after media zero; initial heading is fit once. No runtime correction applied by this diagnostic.'}
        args.out.parent.mkdir(parents=True,exist_ok=True);args.out.write_text(json.dumps(report,indent=2,allow_nan=False))
        print(json.dumps(report,indent=2));return
    poses=optical_poses();maps={tuple(c['axes']):c for c in motion['candidates']}
    accel=np.array(motion['accel']);accel_scores=[]
    for candidate in motion['candidates']:
        axes=candidate['axes'];errors=[]
        for time in [0,30,330]:
            sample=accel[np.argmin(np.abs(accel[:,0]-time)),1:]
            body=sample[np.abs(axes)-1]*np.sign(axes);body/=np.linalg.norm(body)
            expected=poses[time].T@np.array([0.,1.,0.])
            errors.append(float(np.degrees(np.arccos(np.clip(body@expected,-1,1)))))
        accel_scores.append({'axes':axes,'rmsUpDeg':float(np.sqrt(np.mean(np.array(errors)**2))),'trainingErrorsDeg':errors})
    accel_scores.sort(key=lambda row:row['rmsUpDeg'])
    scores=kinematic_scores(np.array(motion['gyro']),accel,motion['candidates'],motion['accelerometerAxes'])
    selected=tuple(scores[0]['axes'])
    results={name:reference_errors(maps[axes],poses) for name,axes in
        [('legacy',(2,1,3)),('direct_zxy',(2,3,1)),('imu_selected',selected)]}
    raw_accel=np.array(motion['accel']);accel_checks=[]
    for time,truth in sorted(poses.items()):
        expected=truth.T@np.array([0.,1.,0.])
        row={'time':time,'opticalBodyUp':expected.tolist(),'windows':[]}
        for half_window in [0,.1,.25,.5]:
            if half_window==0:
                index=int(np.argmin(np.abs(raw_accel[:,0]-time)));a=raw_accel[index,np.abs(motion['accelerometerAxes'])]*np.sign(motion['accelerometerAxes'])
            else:
                nearby=np.abs(raw_accel[:,0]-time)<=half_window
                a=np.median(raw_accel[nearby][:,np.abs(motion['accelerometerAxes'])]*np.sign(motion['accelerometerAxes']),axis=0)
            row['windows'].append({'halfWindowSec':half_window,'bodyAccel':a.tolist(),
                'upErrorDeg':float(np.degrees(np.arccos(np.clip(np.dot(a/np.linalg.norm(a),expected),-1,1))))})
        accel_checks.append(row)
    report={'selectionMethod':'First 90 s IMU-only d(up)/dt=-gyro×up consistency. No reference scores used to select axes.',
        'kinematics':scores,'referenceComparisons':results,
        'accelerometerSelectionTrainingTimes':[0,30,330],'accelerometerRanking':accel_scores,
        'accelerometerAxesUsed':motion['accelerometerAxes'],
        'firstRawAccel':motion['accel'][0],
        'opticalBodyUp0':(poses[0].T@np.array([0.,1.,0.])).tolist(),
        'accelChecks':accel_checks,
        'applied':False,'note':'One yaw alignment at time zero only. No per-frame pose correction or optical retuning.'}
    if args.baseline_report:
        baseline=json.loads(args.baseline_report.read_text())
        if baseline['accelerometerAxesUsed']!=[2,1,3]:raise ValueError('Baseline must use the production legacy accelerometer convention')
        before=baseline['referenceComparisons']['legacy']['frames']
        after=results['imu_selected']['frames']
        comparisons=[{'time':old['time'],'oldOrientationDeg':old['orientationErrorDeg'],'newOrientationDeg':new['orientationErrorDeg'],
            'oldUpDeg':old['upErrorDeg'],'newUpDeg':new['upErrorDeg']} for old,new in zip(before,after)]
        report['acceptance']={'passed':all(row['newOrientationDeg']<row['oldOrientationDeg'] for row in comparisons),
            'criterion':'Lower full orientation error at every reference time after one time-zero heading alignment; a tilt-only improvement is insufficient.',
            'frames':comparisons,'baselineSource':str(args.baseline_report)}
    args.out.parent.mkdir(parents=True,exist_ok=True);args.out.write_text(json.dumps(report,indent=2))
    print(json.dumps({key:value for key,value in report.items() if key not in ['kinematics','accelerometerRanking']},indent=2))
    print('Top training-only accel scores:',json.dumps(accel_scores[:5]))
    print('Top IMU-only scores:',json.dumps(scores[:5]))


if __name__=='__main__':main()
