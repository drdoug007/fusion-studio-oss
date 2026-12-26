#!/usr/bin/env python3
"""Estimate constant raw gyro bias using independently selected local visual motion.

No rendered reference poses enter this fit. Timing/axes and visual branches are
frozen, validation intervals are scored only, and no application state changes.
"""
import argparse
import json
from pathlib import Path
import numpy as np
from scipy.optimize import least_squares
from scipy.spatial.transform import Rotation


def integrate_rates(raw: np.ndarray, dt: float, axes: np.ndarray, bias: np.ndarray) -> Rotation:
    rates=(raw-bias)[:,np.abs(axes)-1]*np.sign(axes)
    q=Rotation.identity()
    for vector in rates:q=q*Rotation.from_rotvec(vector*dt)
    return q


def fit_bias(segments: list[dict], axes: np.ndarray, balance_epochs: bool=False) -> dict:
    training=[s for s in segments if s['training']]
    if len({s['epoch'] for s in training})<3:raise ValueError('Three independent training epochs required')
    def errors(bias: np.ndarray, data: list[dict]) -> np.ndarray:
        return np.concatenate([(s['truth'].inv()*integrate_rates(s['rates'],s['dt'],axes,bias)).as_rotvec() for s in data])
    def solve(data: list[dict]) -> np.ndarray:
        weights=np.repeat([1/sum(v['epoch']==s['epoch'] for v in data) for s in data],3)
        def loss(z: np.ndarray) -> np.ndarray:
            root=np.sqrt(1+z)
            return np.vstack([2*(root-1),1/root,-.5/root**3])*weights
        return least_squares(lambda bias:errors(bias,data),np.zeros(3),bounds=(-.03,.03),
            loss=loss if balance_epochs else 'soft_l1',f_scale=np.deg2rad(.2),xtol=1e-10,ftol=1e-10,gtol=1e-10).x
    bias=solve(training);folds=[]
    for epoch in sorted({s['epoch'] for s in training}):
        vector=solve([s for s in training if s['epoch']!=epoch])
        folds.append({'excludedEpoch':epoch,'rawBiasRadSec':vector.tolist(),
            'differenceFromAllRadSec':float(np.linalg.norm(vector-bias))})
    comparisons=[]
    for s in segments:
        old=float(np.degrees(np.linalg.norm(errors(np.zeros(3),[s]))))
        new=float(np.degrees(np.linalg.norm(errors(bias,[s]))))
        comparisons.append({'time':s['time'],'end':s['end'],'training':s['training'],'beforeDeg':old,'afterDeg':new})
    summary={}
    for flag,name in [(True,'training'),(False,'validation')]:
        rows=[r for r in comparisons if r['training']==flag]
        summary[name]={'count':len(rows),'beforeRmsDeg':float(np.sqrt(np.mean([r['beforeDeg']**2 for r in rows]))) if rows else None,
            'afterRmsDeg':float(np.sqrt(np.mean([r['afterDeg']**2 for r in rows]))) if rows else None}
    reasons=[]
    if max(abs(bias))>.029:reasons.append('bias reaches search bound')
    if max(f['differenceFromAllRadSec'] for f in folds)>.005:reasons.append('bias is unstable under training-epoch removal')
    if not summary['validation']['count'] or summary['validation']['afterRmsDeg']>=summary['validation']['beforeRmsDeg']:
        reasons.append('held-out local rotation RMS did not improve')
    return {'rawBiasRadSec':bias.tolist(),'locallySupported':not reasons,'reasons':reasons,
        'trainingWeighting':'equal_epoch' if balance_epochs else 'equal_interval',
        'trainingEpochs':len({s['epoch'] for s in training}),
        'validationEpochs':len({s['epoch'] for s in segments if not s['training']}),
        'epochRemovalFits':folds,'comparisons':comparisons,'summary':summary,'productionChanged':False,
        'limits':'Constant bias is camera/temperature dependent. Intervals sharing an epoch are correlated and do not establish calibration for other footage. No reference heading or per-frame correction used. Full reference gate still required.'}


def main() -> None:
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--selection',type=Path,required=True);p.add_argument('--telemetry',type=Path,required=True);p.add_argument('--out',type=Path,required=True)
    p.add_argument('--balance-epochs',action='store_true',help='Give each training epoch equal robust-loss weight across its correlated baselines')
    args=p.parse_args();selection=json.loads(args.selection.read_text())
    chosen=selection['gyroRanking'][0];axes=np.asarray(chosen['axes']);shift=chosen['gyroTimeShiftSec']
    gyro=np.asarray(json.loads(args.telemetry.read_text())['gyro']);segments=[]
    for row in selection['intervals']:
        if not row['supported']:continue
        start=row['start']+shift;end=row['end']+shift
        if start<gyro[0,0] or end>gyro[-1,0]:raise ValueError('Gyro interval outside available data')
        count=int(np.ceil((end-start)/.005));dt=(end-start)/count;times=start+(np.arange(count)+.5)*dt
        rates=np.column_stack([np.interp(times,gyro[:,0],gyro[:,i]) for i in [1,2,3]])
        truth=Rotation.from_matrix([l['separated']['cameraDeltaMatrix'] for l in row['lenses']]).mean()
        segments.append({'time':row['start'],'end':row['end'],'epoch':round(row['start']/5),'training':row['training'],
            'rates':rates,'dt':dt,'truth':truth})
    report=fit_bias(segments,axes,args.balance_epochs);report['selectedAxes']=axes.tolist();report['gyroTimeShiftSec']=shift;report['selectionSource']=str(args.selection)
    args.out.write_text(json.dumps(report,indent=2,allow_nan=False));print(json.dumps(report,indent=2))


if __name__=='__main__':main()
