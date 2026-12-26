#!/usr/bin/env python3
"""Read-only sensor-clock, quiet-window gyro and magnetic-reference audit."""
import argparse
import itertools
import json
from pathlib import Path
import numpy as np
from validate_motion_conventions import optical_poses


def summary(values: np.ndarray) -> dict:
    values=np.asarray(values);values=values[np.isfinite(values)]
    if not len(values):return {'count':0}
    return {'count':len(values),'min':float(values.min()),'p05':float(np.percentile(values,5)),
            'median':float(np.median(values)),'p95':float(np.percentile(values,95)),'max':float(values.max())}


def main() -> None:
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('audit',type=Path);parser.add_argument('out',type=Path)
    args=parser.parse_args();data=json.loads(args.audit.read_text());streams={}
    gyro_packets=[p for p in data['packets'] if p['key']=='GYRO' and p['timestampMicros']>=0]
    pts=np.array([p['packetTimeSec'] for p in gyro_packets]);clock=np.array([p['timestampMicros']/1e6 for p in gyro_packets])
    slope,origin=np.polyfit(pts,clock,1)
    for key in ['GYRO','ACCL','MAGN']:
        packets=[p for p in data['packets'] if p['key']==key]
        times=np.array([p['packetTimeSec'] for p in packets]);stmp=np.array([p['timestampMicros']/1e6 for p in packets])
        tick=np.array([p['tickMillis']/1000 for p in packets]);total=np.array([p['totalSamples'] for p in packets]);counts=np.array([p['sampleCount'] for p in packets])
        present=stmp>=0
        # Audit outliers explicitly; never rewrite the source timestamps.
        offsets=stmp-times
        typical=np.median(offsets[present]) if present.any() else 0
        valid=present & (np.abs(offsets-typical)<1)
        row={'packetCount':len(packets),'labels':sorted({p['label'] for p in packets}),
            'units':sorted({p['units'] for p in packets}),'highResolutionClockPackets':int(present.sum()),
            'clockFitRejectedPackets':[p for p,keep,exists in zip(packets,valid,present) if exists and not keep],
            'clockFitPolicy':'Exclude offsets more than 1 second from median STMP-minus-PTS; retain raw packet metadata.',
            'tickClockPackets':int(np.sum(tick>=0)),
            'counterMinusActualCount':summary(np.diff(total)-counts[1:]),
            'packetSampleCounts':summary(counts),'firstPackets':packets[:3]}
        if valid.sum()>=3:
            rate,base=np.polyfit(times[valid],stmp[valid],1)
            row.update({'sensorSecondsPerMediaSecond':float(rate),'sensorOriginSec':float(base),
                'clockFitResidualSec':summary(stmp[valid]-(times[valid]*rate+base)),
                'phaseAgainstGyroClockSec':summary((stmp[valid]-origin)/slope-times[valid]),
                'tickMinusHighResolutionSec':summary(tick[valid]-stmp[valid])})
        streams[key]=row

    gyro=np.array(data['gyro']);accel=np.array(data['accel']);mag=np.array(data['magnetometer'])
    t=np.arange(1,min(90,gyro[-1,0]),.01)
    g=np.column_stack([np.interp(t,gyro[:,0],gyro[:,i]) for i in [1,2,3]])
    a=np.column_stack([np.interp(t,accel[:,0],accel[:,i]) for i in [1,2,3]])
    quiet=[]
    for start in range(0,len(t)-100,100):
        gw=g[start:start+100];aw=a[start:start+100];an=np.linalg.norm(aw,axis=1)
        direction=aw/np.maximum(an[:,None],1e-9)
        if np.linalg.norm(np.std(gw,axis=0))<.005 and np.std(an)<.2 and abs(np.median(an)-9.80665)<.5 and np.linalg.norm(np.std(direction,axis=0))<.015:
            quiet.append({'timeSec':float(t[start]),'rawGyroMean':np.mean(gw,axis=0).tolist()})
    bias={'selectionIntervalSec':[1,90],'criteria':'1 s windows: gyro vector std < .005 rad/s, accel magnitude std < .2 m/s², median norm within .5 m/s² of g, direction std < .015. Slow constant turns remain a confounder.',
          'candidateWindows':quiet,'supported':len(quiet)>=10}
    if quiet:
        means=np.array([row['rawGyroMean'] for row in quiet]);bias['medianRawGyro']=np.median(means,axis=0).tolist()
        bias['rawGyroP95MinusP05']=(np.percentile(means,95,axis=0)-np.percentile(means,5,axis=0)).tolist()

    magnetic={'sampleCount':len(mag),'normRawUnits':summary(np.linalg.norm(mag[:,1:],axis=1)),
              'highResolutionTimestampAvailable':False,'candidateConventionResults':[]}
    poses=optical_poses();training=[0,30,330];validation=[180,375]
    sampled={time:np.median(mag[np.abs(mag[:,0]-time)<=.25,1:],axis=0) for time in training+validation}
    for permutation in itertools.permutations([1,2,3]):
        for signs in itertools.product([-1,1],repeat=3):
            axes=np.array(permutation)*signs
            world={time:poses[time]@(value[np.abs(axes)-1]*np.sign(axes)) for time,value in sampled.items()}
            direction={time:value/np.linalg.norm(value) for time,value in world.items()}
            field=np.mean([direction[time] for time in training],axis=0);field/=np.linalg.norm(field)
            errors={time:float(np.degrees(np.arccos(np.clip(value@field,-1,1)))) for time,value in direction.items()}
            magnetic['candidateConventionResults'].append({'axes':axes.tolist(),'trainingRmsDirectionDeg':float(np.sqrt(np.mean([errors[t]**2 for t in training]))),
                'validationDirectionErrorsDeg':{str(t):errors[t] for t in validation},'worldFieldUnit':field.tolist(),
                'horizontalFraction':float(np.hypot(field[0],field[2]))})
    magnetic['candidateConventionResults'].sort(key=lambda row:row['trainingRmsDirectionDeg'])
    best=magnetic['candidateConventionResults'][0]
    report={'source':data['source'],'streams':streams,'gyroBias':bias,'magnetometer':magnetic,
        'productionChanged':False,'limits':'Packet-interpolated timestamps remain in samples. No gyro bias or magnetic correction applied. TICK semantics and absolute clock origins need validation; magnetic training/validation use optical reference poses, not the Madgwick output.'}
    args.out.parent.mkdir(parents=True,exist_ok=True);args.out.write_text(json.dumps(report,indent=2))
    print(json.dumps({'clocks':{key:{k:v for k,v in row.items() if k not in ['firstPackets']} for key,row in streams.items()},
        'quietWindowCount':len(quiet),'bias':{k:v for k,v in bias.items() if k!='candidateWindows'},
        'magNorm':magnetic['normRawUnits'],'bestMagConvention':best},indent=2))


if __name__=='__main__':main()
