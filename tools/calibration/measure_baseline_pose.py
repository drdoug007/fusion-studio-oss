#!/usr/bin/env python3
"""Measure global orientation residual without warping images or fitting lenses."""
import argparse
import json
from pathlib import Path
import cv2
import numpy as np
from scipy.spatial.transform import Rotation
from validate_projection import features, matches, spatially_consistent, reference_rays, robust_rotation, transform_points, angles, stats


def main() -> None:
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('directory',type=Path,help='Output directory from capture_reference_baseline.py')
    args=parser.parse_args()
    source=cv2.imread(str(args.directory/'original-neutral-heading180.png'),cv2.IMREAD_GRAYSCALE)
    reference=cv2.imread(str(args.directory/'reference.png'),cv2.IMREAD_GRAYSCALE)
    if source is None or reference is None or source.shape!=reference.shape:raise ValueError('Missing equal-size baseline frames')
    cv2.setNumThreads(4);cv2.setRNGSeed(42)
    all_regions=[[0,0,1,1]]
    sp,sd=features(source,True,all_regions)
    rp,rd=features(reference,True,all_regions)
    linked=spatially_consistent(matches(sd,rd,.68,sp,rp),sp,rp,reference.shape[1])
    # One physical target corner per match; alternate descriptor orientations
    # cannot inflate support. The fit regions avoid the two displayed seams.
    unique={}
    for i,j,ratio in sorted(linked,key=lambda row:row[2]):unique.setdefault(tuple(round(v/2) for v in rp[j].pt),(i,j,ratio))
    linked=list(unique.values())
    a=np.array([sp[i].pt for i,_,_ in linked]).reshape(-1,2)
    b=np.array([rp[j].pt for _,j,_ in linked]).reshape(-1,2)
    height,width=reference.shape
    regions=[[.32,.2,.62,.62],[.84,.2,.95,.6]]
    fit=np.zeros(len(b),bool)
    for left,top,right,bottom in regions:
        fit|=(b[:,0]>=left*width)&(b[:,0]<right*width)&(b[:,1]>=top*height)&(b[:,1]<bottom*height)
    source_rays=reference_rays(a,width,height);target_rays=reference_rays(b,width,height)
    rotation=robust_rotation(source_rays[fit],target_rays[fit])
    if rotation is None:raise ValueError('Insufficient non-seam pose support')
    before=angles(source_rays,target_rays)
    after=angles(transform_points(source_rays,rotation),target_rays)
    report={'pairCount':len(linked),'poseRegionCount':int(fit.sum()),'referencePoseRegions':regions,
        'rotationMatrixRowVectors':rotation.tolist(),
        'rotationMagnitudeDeg':float(Rotation.from_matrix(rotation.T).magnitude()*180/np.pi),
        'before':stats(before.tolist()),'afterGlobalPoseOnly':stats(after.tolist()),
        'nonFitRegionBefore':stats(before[~fit].tolist()),'nonFitRegionAfter':stats(after[~fit].tolist()),
        'observations':[{'baselinePixel':x.tolist(),'referencePixel':y.tolist(),'usedForPoseRegion':bool(f),
            'beforeDeg':float(old),'afterDeg':float(new)} for x,y,f,old,new in zip(a,b,fit,before,after)],
        'applied':False,'note':'Read-only point/ray diagnostic. Images were not warped, calibration was not retuned, and the live app was not changed. Non-fit regions may include parallax, moving subjects and remaining false matches. This is not a new held-out optical-model validation.'}
    (args.directory/'pose.json').write_text(json.dumps(report,indent=2))
    print(json.dumps({key:value for key,value in report.items() if key!='observations'},indent=2))


if __name__=='__main__':main()
