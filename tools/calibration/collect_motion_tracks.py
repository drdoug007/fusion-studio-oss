#!/usr/bin/env python3
"""Collect spatially distributed static-scene tracks at several frame baselines.

Diagnostic only: decodes bounded source frames, never renders a panorama or
changes application state. Static-region polygons must be explicitly supplied.
"""
import argparse
import json
from fractions import Fraction
from pathlib import Path
import cv2
import numpy as np
from scipy.spatial.transform import Rotation
from validate_projection import frame, run, Hypothesis, lens_rays
from validate_visual_motion import frame_interval, rotation_fit


def region_mask(shape: tuple[int,int], polygons: list) -> np.ndarray:
    height,width=shape;mask=np.zeros(shape,np.uint8)
    for polygon in polygons:
        uv=np.asarray(polygon,dtype=float)
        if uv.ndim!=2 or uv.shape[1]!=2 or len(uv)<3 or not np.isfinite(uv).all() or np.any((uv<0)|(uv>1)):
            raise ValueError('Static regions must be polygons of at least three finite UV points in [0,1]')
        cv2.fillPoly(mask,[np.rint(uv*[width,height]-.5).astype(np.int32)],255)
    return mask


def distributed_corners(gray: np.ndarray, mask: np.ndarray, grid: int=8, per_cell: int=30) -> np.ndarray:
    """Detect corners within each cell, preventing a small textured patch dominating."""
    height,width=gray.shape;points=[]
    for row in range(grid):
        for col in range(grid):
            left,right=col*width//grid,(col+1)*width//grid
            top,bottom=row*height//grid,(row+1)*height//grid
            cell=gray[top:bottom,left:right];allowed=mask[top:bottom,left:right]
            found=cv2.goodFeaturesToTrack(cell,per_cell,.015,8,mask=allowed,blockSize=5)
            if found is not None:points.extend(found[:,0]+[left,top])
    return np.asarray(points,dtype=np.float32).reshape(-1,1,2)


def track(a: np.ndarray, b: np.ndarray, points: np.ndarray) -> tuple[np.ndarray,np.ndarray]:
    if not len(points):return np.empty((0,2)),np.empty((0,2))
    forward,ok,error=cv2.calcOpticalFlowPyrLK(a,b,points,None,winSize=(31,31),maxLevel=4)
    reverse,rok,_=cv2.calcOpticalFlowPyrLK(b,a,forward,None,winSize=(31,31),maxLevel=4)
    x=points[:,0];y=forward[:,0];height,width=a.shape
    good=(ok.ravel()>0)&(rok.ravel()>0)&(error.ravel()<20)
    good&=np.linalg.norm(reverse-points,axis=2).ravel()<.6
    good&=np.isfinite(y).all(axis=1)&(y[:,0]>=1)&(y[:,0]<width-1)&(y[:,1]>=1)&(y[:,1]<height-1)
    return x[good],y[good]


def source_rate(ffmpeg: str, file: Path) -> float:
    probe=json.loads(run([ffmpeg.replace('ffmpeg','ffprobe'),'-v','error','-select_streams','v:0',
        '-show_entries','stream=avg_frame_rate','-of','json',str(file)]))
    return float(Fraction(probe['streams'][0]['avg_frame_rate']))


def merge_observations(previous: dict, current: dict) -> list[dict]:
    for key in ['frameRate','sourceFrameSize','metadataFingerprint','sourceFiles']:
        if previous[key]!=current[key]:raise ValueError(f'Track merge differs in {key}')
    combined=previous['observations']+current['observations']
    keys=[(row['startFrame'],row['baselineFrames']) for row in combined]
    if len(set(keys))!=len(keys):raise ValueError('Duplicate frame intervals in track merge')
    return sorted(combined,key=lambda row:(row['startFrame'],row['baselineFrames']))


def main() -> None:
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--front',type=Path,required=True);parser.add_argument('--back',type=Path,required=True)
    parser.add_argument('--out',type=Path,required=True)
    parser.add_argument('--regions',type=Path)
    parser.add_argument('--merge-tracks',type=Path,help='Append distinct intervals from a compatible saved collection')
    parser.add_argument('--times',nargs='+',type=float,default=[1,30,180,330,375])
    parser.add_argument('--training-times',nargs='+',type=float,default=[1,30,330])
    parser.add_argument('--baselines',nargs='+',type=int,default=[3,15,30])
    parser.add_argument('--contact-sheet',action='store_true')
    parser.add_argument('--ffmpeg',default='/opt/homebrew/bin/ffmpeg')
    args=parser.parse_args()
    if not args.contact_sheet and not args.regions:parser.error('--regions is required for tracking')
    if any(n<1 for n in args.baselines):parser.error('Baselines must be positive frame counts')
    rates=[source_rate(args.ffmpeg,file) for file in [args.front,args.back]]
    if rates[0]!=rates[1] or rates[0]<=0:raise ValueError('Matching positive source frame rates required')
    args.out.mkdir(parents=True,exist_ok=True)
    regions=json.loads(args.regions.read_text()) if args.regions else None
    doc=json.loads(Path('calibration-results/0640/landmarks.json').read_text())
    frozen=json.loads(Path('calibration-results/0640/metrics.json').read_text())
    h=Hypothesis(**frozen['bestTrainingCandidate']['hypothesis'])
    sheet=np.zeros((len(args.times)*696,1352,3),np.uint8);observations=[];size=None
    for row,time in enumerate(args.times):
        start,_,index=frame_interval(time,rates[0],1);sources=[]
        for col,(back,file) in enumerate([(False,args.front),(True,args.back)]):
            gray=frame(args.ffmpeg,file,start,1352);height,width=gray.shape;size=[width,height]
            mask=region_mask(gray.shape,regions[str(float(time))]['back' if back else 'front']) if regions else None
            image=cv2.cvtColor(cv2.resize(gray,(676,656)),cv2.COLOR_GRAY2BGR)
            if mask is not None:
                contours,_=cv2.findContours(cv2.resize(mask,(676,656),interpolation=cv2.INTER_NEAREST),cv2.RETR_EXTERNAL,cv2.CHAIN_APPROX_SIMPLE)
                cv2.drawContours(image,contours,-1,(0,255,255),2)
            sheet[row*696+40:(row+1)*696,col*676:(col+1)*676]=image
            cv2.putText(sheet,f'{"Back" if back else "Front"} {start:.3f}s',(col*676+12,row*696+27),cv2.FONT_HERSHEY_SIMPLEX,.7,(255,255,255),1,cv2.LINE_AA)
            if not args.contact_sheet:
                sources.append((back,file,gray,distributed_corners(gray,mask)))
        if args.contact_sheet:continue
        for count in args.baselines:
            end=(index+count)/rates[0];lenses=[]
            for back,file,a,points in sources:
                b=frame(args.ffmpeg,file,end,1352);x,y=track(a,b,points)
                lens={'back':back,'pointsA':x.tolist(),'pointsB':y.tolist(),'candidateCorners':len(points)}
                ra=lens_rays((x+.5)/size,back,doc['profile'],h,size[0]/size[1])
                rb=lens_rays((y+.5)/size,back,doc['profile'],h,size[0]/size[1])
                try:
                    matrix,inliers,error=rotation_fit(ra,rb)
                    lens.update({'matrix':matrix.tolist(),'inliers':int(inliers.sum()),
                        'rmsDeg':float(np.sqrt(np.mean(error[inliers]**2))),'inlierMask':inliers.tolist()})
                except ValueError as exc:lens['rotationOnlyFailure']=str(exc)
                lenses.append(lens)
            disagreement=None
            if all('matrix' in lens for lens in lenses):
                disagreement=float(np.degrees((Rotation.from_matrix(lenses[0]['matrix']).inv()*Rotation.from_matrix(lenses[1]['matrix'])).magnitude()))
            observations.append({'start':start,'end':end,'startFrame':index,'anchor':time,'baselineFrames':count,
                'training':time in args.training_times,'lensDisagreementDeg':disagreement,'lenses':lenses})
            print(json.dumps({'time':start,'frames':count,'tracks':[len(l['pointsA']) for l in lenses]}),flush=True)
    cv2.imwrite(str(args.out/'regions.jpg'),sheet)
    if not args.contact_sheet:
        report={'observations':observations,'frameRate':rates[0],'sourceFrameSize':size,
            'metadataFingerprint':frozen['metadataFingerprint'],'sourceFiles':{'front':str(args.front),'back':str(args.back)},
            'regions':regions,'baselinesFrames':args.baselines,'productionChanged':False,
            'limits':'Manually reviewed static regions may contain moving features; all model support checks still apply. Baselines at one anchor are correlated, not independent epochs.'}
        if args.merge_tracks:
            previous=json.loads(args.merge_tracks.read_text())
            report['observations']=merge_observations(previous,report)
            report['mergedFrom']=str(args.merge_tracks)
        (args.out/'tracks.json').write_text(json.dumps(report,separators=(',',':'),allow_nan=False))


if __name__=='__main__':main()
