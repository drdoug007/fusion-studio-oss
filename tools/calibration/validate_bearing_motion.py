#!/usr/bin/env python3
"""Read-only central-bearing rotation/translation separation for saved source tracks.

Fits b ~ R*a*depth + t to unit bearings, including rays behind the optical
equator. No panorama rendering, app control or metric translation is involved.
"""
import argparse
import hashlib
import itertools
import json
from pathlib import Path
import numpy as np
from scipy.optimize import least_squares
from scipy.spatial.transform import Rotation
from validate_projection import Hypothesis, lens_rays
from validate_visual_motion import integrate


def unit(v: np.ndarray) -> np.ndarray:
    return v / np.maximum(np.linalg.norm(v, axis=-1, keepdims=True), 1e-12)


def skew(v: np.ndarray) -> np.ndarray:
    x,y,z=v
    return np.array([[0.,-z,y],[z,0.,-x],[-y,x,0.]])


def apply_matrix(points: np.ndarray, matrix: np.ndarray) -> np.ndarray:
    # Avoid Accelerate BLAS's stale floating-status warnings on short 3D vectors.
    return np.einsum('nj,ij->ni',points,matrix,optimize=False)


def essential_fit(a: np.ndarray, b: np.ndarray) -> np.ndarray:
    """b.T E a = 0, E=[t]x R; linear fit followed by essential constraint."""
    design=np.einsum('ni,nj->nij',b,a).reshape(-1,9)
    # full_matrices is necessary for the nullspace of a minimal 8x9 system.
    _,_,vt=np.linalg.svd(design,full_matrices=len(a)<9)
    u,s,vt=np.linalg.svd(vt[-1].reshape(3,3))
    return (u @ np.diag([(s[0]+s[1])/2]*2+[0.])) @ vt


def epipolar_residual(a: np.ndarray, b: np.ndarray, e: np.ndarray) -> np.ndarray:
    ea=apply_matrix(a,e);etb=apply_matrix(b,e.T)
    value=np.sum(b*ea,axis=1)
    # Tangent-plane Sampson approximation, in radians on the bearing sphere.
    denom=np.sqrt(np.maximum(np.sum(ea*ea+etb*etb,axis=1)-2*value*value,1e-18))
    return value/denom


def depths(a: np.ndarray, b: np.ndarray, r: np.ndarray, t: np.ndarray) -> tuple[np.ndarray,np.ndarray]:
    ra=apply_matrix(a,r);c=np.sum(ra*b,axis=1)
    ta=np.sum(ra*t,axis=1);tb=np.sum(b*t,axis=1);denom=np.maximum(1-c*c,1e-15)
    da=(-ta+c*tb)/denom;db=(tb-c*ta)/denom
    return da,db


def pose_from_essential(e: np.ndarray, a: np.ndarray, b: np.ndarray) -> tuple[np.ndarray,np.ndarray]:
    u,_,vt=np.linalg.svd(e)
    if np.linalg.det(u)<0:u[:,-1]*=-1
    if np.linalg.det(vt)<0:vt[-1]*=-1
    w=np.array([[0.,-1.,0.],[1.,0.,0.],[0.,0.,1.]])
    candidates=[]
    for r in [u@w@vt,u@w.T@vt]:
        for t in [u[:,2],-u[:,2]]:
            da,db=depths(a,b,r,t)
            candidates.append((int(np.sum((da>0)&(db>0))),r,t))
    _,r,t=max(candidates,key=lambda row:row[0])
    return r,t


def refine_pose(a: np.ndarray, b: np.ndarray, r: np.ndarray, t: np.ndarray) -> tuple[np.ndarray,np.ndarray,bool]:
    # Two local tangent coordinates constrain translation to a unit direction.
    helper=np.eye(3)[np.argmin(np.abs(t))]
    u=unit(np.cross(t,helper));v=np.cross(t,u)
    def unpack(x):
        return Rotation.from_rotvec(x[:3]).as_matrix()@r,unit(t+x[3]*u+x[4]*v)
    def residual(x):
        rr,tt=unpack(x)
        return epipolar_residual(a,b,skew(tt)@rr)
    fit=least_squares(residual,np.zeros(5),loss='soft_l1',f_scale=np.deg2rad(.1),
                      max_nfev=100,xtol=1e-10,ftol=1e-10,gtol=1e-10)
    rr,tt=unpack(fit.x)
    return rr,tt,bool(fit.success)


def homography_fit(a: np.ndarray, b: np.ndarray) -> np.ndarray:
    cross=np.array([skew(ray) for ray in b])
    design=np.einsum('nik,nj->nikj',cross,a).reshape(-1,9)
    _,_,vt=np.linalg.svd(design,full_matrices=False)
    return vt[-1].reshape(3,3)


def homography_error(a: np.ndarray, b: np.ndarray, h: np.ndarray) -> np.ndarray:
    return np.arccos(np.clip(np.abs(np.sum(unit(apply_matrix(a,h))*b,axis=1)),0,1))


def homography_support(a: np.ndarray, b: np.ndarray, threshold: float, iterations: int=250) -> np.ndarray:
    rng=np.random.default_rng(92);best=np.zeros(len(a),bool)
    for _ in range(iterations):
        indices=rng.choice(len(a),4,replace=False)
        h=homography_fit(a[indices],b[indices])
        keep=homography_error(a,b,h)<threshold
        if keep.sum()>best.sum():best=keep
    if best.sum()>=8:
        h=homography_fit(a[best],b[best]);best=homography_error(a,b,h)<threshold
    return best


def separation_fit(a: np.ndarray, b: np.ndarray, iterations: int=1000) -> dict:
    """Independent per-lens pose with support and degeneracy diagnostics."""
    a=np.asarray(a);b=np.asarray(b)
    finite=np.isfinite(a).all(axis=1)&np.isfinite(b).all(axis=1)&(np.linalg.norm(a,axis=1)>1e-8)&(np.linalg.norm(b,axis=1)>1e-8)
    indices=np.flatnonzero(finite);a=unit(a[finite]);b=unit(b[finite])
    if len(a)<60:raise ValueError('Fewer than 60 valid tracks')
    rng=np.random.default_rng(48)
    order=rng.permutation(len(a));held=order[::4];train=np.setdiff1d(order,held)
    threshold=np.deg2rad(.15);best=np.zeros(len(train),bool)
    aa,bb=a[train],b[train]
    for _ in range(iterations):
        sample=rng.choice(len(train),8,replace=False)
        e=essential_fit(aa[sample],bb[sample])
        keep=np.abs(epipolar_residual(aa,bb,e))<threshold
        if keep.sum()>best.sum():best=keep
    if best.sum()<24:raise ValueError('No supported essential-matrix consensus')
    e=essential_fit(aa[best],bb[best]);r,t=pose_from_essential(e,aa[best],bb[best])
    converged=True
    for _ in range(3):
        r,t,success=refine_pose(aa[best],bb[best],r,t);converged&=success
        best=np.abs(epipolar_residual(aa,bb,skew(t)@r))<threshold
        if best.sum()<24:raise ValueError('Refined essential consensus collapsed')
    # Held-out points are never used to fit/refine the pose.
    error=np.abs(epipolar_residual(a,b,skew(t)@r));keep=error<threshold
    da,db=depths(aa[best],bb[best],r,t)
    positive=(da>0)&(db>0)
    parallax=np.degrees(np.arccos(np.clip(np.sum(apply_matrix(aa[best],r)*bb[best],axis=1),-1,1)))
    planar=homography_support(aa[best],bb[best],np.deg2rad(.25))
    # Independent linear re-initializations expose some weak/ambiguous solutions;
    # this is a stability diagnostic, not a statistically calibrated confidence bound.
    bootstrap=[]
    for _ in range(8):
        subset=rng.choice(np.flatnonzero(best),max(16,int(best.sum()*.7)),replace=False)
        rr,tt=pose_from_essential(essential_fit(aa[subset],bb[subset]),aa[subset],bb[subset])
        rr,tt,success=refine_pose(aa[subset],bb[subset],rr,tt)
        bootstrap.append(float(np.degrees((Rotation.from_matrix(r).inv()*Rotation.from_matrix(rr)).magnitude())) if success else 180.)
    spread=np.linalg.svd(aa[best]-np.mean(aa[best],axis=0),compute_uv=False)
    cheirality=float(np.mean(positive));planar_fraction=float(np.mean(planar))
    held_fraction=float(np.mean(keep[held]));median_parallax=float(np.median(parallax[positive])) if positive.any() else 0.
    stability=float(np.percentile(bootstrap,95));reasons=[]
    if not converged:reasons.append('nonlinear refinement did not converge')
    if best.sum()<40:reasons.append('fewer than 40 training inliers')
    if held_fraction<.5 or keep[held].sum()<12:reasons.append('insufficient held-out track support')
    if cheirality<.85:reasons.append('ambiguous positive-depth solution')
    if median_parallax<.25:reasons.append('weak translation parallax')
    if planar_fraction>=.9:reasons.append('homography-dominated scene (planar or rotation-only ambiguity)')
    if stability>.5:reasons.append('unstable rotation under subset refits')
    if spread[1]/max(spread[0],1e-12)<.1:reasons.append('nearly collinear angular support')
    return {'supported':not reasons,'reasons':reasons,'cameraDeltaMatrix':r.T.tolist(),
        'bearingTransformMatrix':r.tolist(),'translationDirectionInSecondBody':t.tolist(),
        'trackCount':len(a),'trainingInliers':int(best.sum()),'heldOutCount':len(held),
        'heldOutInlierFraction':held_fraction,'positiveDepthFraction':cheirality,
        'medianParallaxDeg':median_parallax,'homographySupportFraction':planar_fraction,
        'rotationSubsetP95Deg':stability,'subsetRotationErrorsDeg':bootstrap,
        'heldOutEpipolarMedianDeg':float(np.degrees(np.median(error[held]))),
        'heldOutEpipolarP90Deg':float(np.degrees(np.percentile(error[held],90))),
        'angularSpreadSingularValues':spread.tolist(),
        'inlierTrackIndices':indices[keep].tolist(),'heldOutTrackIndices':indices[held].tolist()}


def rank_gyro(rows: list[dict], gyro: np.ndarray) -> tuple[list[dict],dict]:
    axes=[list(np.array(p)*s) for p in itertools.permutations([1,2,3]) for s in itertools.product([-1,1],repeat=3)]
    axes=[[int(v) for v in axis] for axis in axes];ranked=[]
    supported=[r for r in rows if r['supported'] and r['start']>.2]
    counts={key:sum(row['training']==key for row in supported) for key in [True,False]}
    epochs={key:len({round(row['start']/5) for row in supported if row['training']==key}) for key in [True,False]}
    support={'trainingIntervals':counts[True],'validationIntervals':counts[False],
        'trainingEpochs':epochs[True],'validationEpochs':epochs[False]}
    if epochs[True]<3 or epochs[False]<2:return [],support
    for shift in np.arange(-.2,.201,.02):
        errors={True:[[] for _ in axes],False:[[] for _ in axes]}
        for row in supported:
            predicted=integrate(gyro,row['start']+shift,row['end']+shift,axes)
            for lens in row['lenses']:
                truth=Rotation.from_matrix(lens['separated']['cameraDeltaMatrix'])
                for i,value in enumerate(np.degrees((predicted.inv()*truth).magnitude())):
                    errors[row['training']][i].append(float(value))
        for i,axis in enumerate(axes):
            ranked.append({'axes':axis,'gyroTimeShiftSec':round(float(shift),5),
                'trainingRmsDeg':float(np.sqrt(np.mean(np.square(errors[True][i])))),
                'validationRmsDeg':float(np.sqrt(np.mean(np.square(errors[False][i]))))})
    return sorted(ranked,key=lambda r:r['trainingRmsDeg']),support


def frozen_selection(rows: list[dict], source: Path) -> tuple[list[dict],dict]:
    chosen=json.loads(source.read_text())['gyroRanking'][0]
    supported=[r for r in rows if r['supported'] and r['start']>.2]
    support={name:sum(row['training']==flag for row in supported) for flag,name in [(True,'trainingIntervals'),(False,'validationIntervals')]}
    support.update({name:len({round(row['start']/5) for row in supported if row['training']==flag})
        for flag,name in [(True,'trainingEpochs'),(False,'validationEpochs')]})
    return [{'axes':chosen['axes'],'gyroTimeShiftSec':chosen['gyroTimeShiftSec'],
        'selectionMethod':'Frozen prior source-motion selection; not re-ranked'}],support


def main() -> None:
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--tracks',type=Path,default=Path('calibration-results/0640-visual-motion/measurements.json'))
    parser.add_argument('--telemetry',type=Path,required=True)
    parser.add_argument('--out',type=Path,required=True)
    parser.add_argument('--frozen-selection',type=Path,help='Preserve prior gyro axes/timing instead of re-ranking on this collection')
    args=parser.parse_args();tracks=json.loads(args.tracks.read_text())
    doc=json.loads(Path('calibration-results/0640/landmarks.json').read_text())
    frozen=json.loads(Path('calibration-results/0640/metrics.json').read_text())
    if tracks.get('metadataFingerprint',frozen['metadataFingerprint'])!=frozen['metadataFingerprint']:
        raise ValueError('Track metadata fingerprint differs from frozen projection')
    h=Hypothesis(**frozen['bestTrainingCandidate']['hypothesis']);size=np.array(tracks.get('sourceFrameSize',[1352,1312]));rows=[]
    if size.shape!=(2,) or np.any(size<=0):raise ValueError('Invalid source frame size')
    for source_index,observation in enumerate(tracks['observations']):
        row={key:observation[key] for key in ['start','end','training','lensDisagreementDeg']};row['lenses']=[]
        row['sourceTrackRow']=source_index
        for key in ['anchor','baselineFrames']:
            if key in observation:row[key]=observation[key]
        for lens in observation['lenses']:
            result={'back':lens['back']}
            try:
                a=lens_rays((np.array(lens['pointsA'])+.5)/size,lens['back'],doc['profile'],h,size[0]/size[1])
                b=lens_rays((np.array(lens['pointsB'])+.5)/size,lens['back'],doc['profile'],h,size[0]/size[1])
                separated=separation_fit(a,b);result['separated']=separated
                separated['rotationOnlyDifferenceDeg']=float(np.degrees((Rotation.from_matrix(lens['matrix']).inv()*Rotation.from_matrix(separated['cameraDeltaMatrix'])).magnitude())) if 'matrix' in lens else None
            except ValueError as exc:result['separated']={'supported':False,'reasons':[str(exc)]}
            row['lenses'].append(result)
        poses=[l['separated'].get('cameraDeltaMatrix') for l in row['lenses']]
        disagreement=None
        if len(poses)==2 and all(p is not None for p in poses):
            disagreement=float(np.degrees((Rotation.from_matrix(poses[0]).inv()*Rotation.from_matrix(poses[1])).magnitude()))
        row['separatedDisagreementDeg']=disagreement
        row['supported']=all(l['separated']['supported'] for l in row['lenses']) and disagreement is not None and disagreement<.5
        rows.append(row)
        print(json.dumps({'time':row['start'],'oldDisagreementDeg':row['lensDisagreementDeg'],
            'newDisagreementDeg':disagreement,'supported':row['supported'],
            'reasons':[l['separated']['reasons'] for l in row['lenses']]}),flush=True)
    if args.frozen_selection:ranking,support=frozen_selection(rows,args.frozen_selection)
    else:ranking,support=rank_gyro(rows,np.asarray(json.loads(args.telemetry.read_text())['gyro']))
    comparable=[r for r in rows if r['separatedDisagreementDeg'] is not None and r['lensDisagreementDeg'] is not None]
    summary={'pairedIntervals':len(comparable),'supportedIntervals':sum(r['supported'] for r in rows),
        'improvedDisagreementIntervals':sum(r['separatedDisagreementDeg']<r['lensDisagreementDeg'] for r in comparable),
        'rotationOnlyMedianDisagreementDeg':float(np.median([r['lensDisagreementDeg'] for r in comparable])) if comparable else None,
        'separatedMedianDisagreementDeg':float(np.median([r['separatedDisagreementDeg'] for r in comparable])) if comparable else None}
    by_baseline=[]
    for count in sorted({r['baselineFrames'] for r in rows if 'baselineFrames' in r}):
        group=[r for r in rows if r.get('baselineFrames')==count]
        values=[r['separatedDisagreementDeg'] for r in group if r['separatedDisagreementDeg'] is not None]
        by_baseline.append({'frames':count,'intervals':len(group),'supported':sum(r['supported'] for r in group),
            'medianDisagreementDeg':float(np.median(values)) if values else None})
    report={'sourceTracks':str(args.tracks),'sourceTracksSha256':hashlib.sha256(args.tracks.read_bytes()).hexdigest(),
        'metadataFingerprint':frozen['metadataFingerprint'],'sourceFrameSize':size.tolist(),
        'summary':summary,'baselines':by_baseline,
        'frozenSelectionSource':str(args.frozen_selection) if args.frozen_selection else None,
        'intervals':rows,'gyroRanking':ranking,'gyroSupport':support,'productionChanged':False,
        'referenceGate':{'evaluated':False,'passed':False,'reason':
            'No candidate promoted: insufficient independent motion support.' if not ranking else
            'Local motion candidate requires lower full-orientation error at every frozen 0/180/375 s checkpoint before application.'},
        'limits':'Translation direction has arbitrary scale and is lens-centred, not body-centred. Lens baseline is not estimated. Each lens is independently central. Point holdout is not temporal validation. No manufacturer equivalence or metric depth is claimed.'}
    args.out.parent.mkdir(parents=True,exist_ok=True);args.out.write_text(json.dumps(report,indent=2,allow_nan=False))
    print(json.dumps({'summary':summary,'gyroSupport':support,'topGyro':ranking[:3],'applied':False}),flush=True)


if __name__=='__main__':main()
