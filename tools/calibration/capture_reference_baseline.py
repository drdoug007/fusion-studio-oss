#!/usr/bin/env python3
"""Capture a neutral, original-source baseline through the existing exporter.

Starts its own authenticated loopback sidecar, never touches the live app or
presets, and stops only that child on completion. No lens fitting or grading.
"""
import argparse
import hashlib
import json
from pathlib import Path
import selectors
import subprocess
import time
import urllib.request
import urllib.parse
import urllib.error
import cv2
import numpy as np


def run(command: list[str]) -> bytes:
    return subprocess.run(command, check=True, capture_output=True, timeout=120).stdout


def main() -> None:
    parser=argparse.ArgumentParser(description=__doc__)
    for key in ['front','back','reference','out']:
        parser.add_argument('--'+key,type=Path,required=True)
    parser.add_argument('--sidecar',type=Path,default=Path('src-tauri/binaries/fusion-sidecar-aarch64-apple-darwin'))
    parser.add_argument('--ffmpeg',default='/opt/homebrew/bin/ffmpeg')
    parser.add_argument('--time',type=float,default=0)
    parser.add_argument('--compare-prepared',action='store_true')
    args=parser.parse_args()
    if not 0<=args.time<420 or args.time!=args.time:parser.error('Use a bounded time inside the first source chapter')
    front,back,reference=[path.resolve(strict=True) for path in [args.front,args.back,args.reference]]
    args.out.mkdir(parents=True,exist_ok=True)
    out=args.out.resolve()
    profile=json.loads(run([str(args.sidecar.resolve()),'--inspect-calibration',str(front)]))
    back_profile=json.loads(run([str(args.sidecar.resolve()),'--inspect-calibration',str(back)]))
    if not profile.get('available') or profile.get('fingerprint')!=back_profile.get('fingerprint'):
        raise ValueError('Original pair must have matching metadata')

    def frame(file: Path, name: str, width: int, height: int, seek: float) -> None:
        run([args.ffmpeg,'-v','error','-y','-ss',str(seek),'-i',str(file),'-map','0:v:0','-frames:v','1',
             '-vf',f'scale={width}:{height}','-pix_fmt','rgb24',str(out/name)])

    def probe(file: Path) -> dict:
        return json.loads(run([args.ffmpeg.replace('ffmpeg','ffprobe'),'-v','error','-select_streams','v:0',
            '-show_entries','stream=width,height,pix_fmt,color_range,color_space,color_transfer,color_primaries,duration',
            '-of','json',str(file)]))

    frame(reference,'reference.png',1280,640,args.time)
    frame(front,'front-original.png',676,656,args.time)
    frame(back,'back-original.png',676,656,args.time)
    common={'sourceFront':str(front),'sourceBack':str(back),'width':2560,'height':1280,'lensMode':2,
        'lensFovDeg':195,'featherDeg':12,'backYawDeg':0,'backPitchDeg':0,'backRollDeg':0,
        'frontGain':1,'backGain':1,'frontSat':1,'backSat':1,'edgeLift':0,
        'frontCenterX':.5,'frontCenterY':.5,'backCenterX':.5,'backCenterY':.5,'frontRadius':.453,'backRadius':.453,
        'frontSyncSec':0,'backSyncSec':0,'stabilize':'true','startSec':args.time,'endSec':args.time+.12}
    for lens in ['front','back']:
        for channel in ['Red','Green','Blue']:common[lens+channel+'Gain']=1
    variants=[('original-neutral',front,back,{})]
    if args.compare_prepared:
        # Same selected pair's deterministic preparation path; no directory scan.
        digest=hashlib.sha256(f'sync-v4|{front}|{back}'.encode()).hexdigest()[:12]
        prepared=front.parent.parent/'.fusionstudio'/'prepared'
        pf,pb=prepared/(digest+'_front.mp4'),prepared/(digest+'_back.mp4')
        if pf.is_file() and pb.is_file():
            frame(pf,'front-prepared.png',676,656,args.time)
            frame(pb,'back-prepared.png',676,656,args.time)
            variants.extend([('prepared-neutral',pf,pb,{}),('prepared-saved-gains',pf,pb,{'frontGain':.9,'backGain':1.2})])
        else:print('Prepared pair unavailable at the selected originals\' cache path; comparing originals only.',flush=True)
    manifest={'timeSec':args.time,'metadata':profile,'originals':{'front':probe(front),'back':probe(back)},
              'reference':probe(reference),'variants':[],'liveAppModified':False,
              'sidecarSha256':hashlib.sha256(args.sidecar.read_bytes()).hexdigest(),
              'note':'Reference MP4 color settings are not inferred from screenshots. No proprietary GoPro grade is reproduced. Heading alternative is an exact half-width cyclic pixel shift, not a lens-model change.'}
    with (out/'sidecar.log').open('w') as log:
        child=subprocess.Popen([str(args.sidecar.resolve())],stdout=subprocess.PIPE,stderr=log,text=True)
        try:
            token=None;port=None;deadline=time.monotonic()+15
            selector=selectors.DefaultSelector();selector.register(child.stdout,selectors.EVENT_READ)
            # The native handshake is two short lines; read bytes via the pipe
            # to avoid TextIO buffering hiding the second line from select().
            import os
            pending=''
            while time.monotonic()<deadline and (not token or not port):
                if child.poll() is not None:raise RuntimeError('Diagnostic sidecar exited before ready')
                if not selector.select(.2):continue
                pending+=os.read(child.stdout.fileno(),4096).decode()
                while '\n' in pending:
                    line,pending=pending.split('\n',1)
                    if line.startswith('UI_AUTH:'):token=line.split(':',1)[1]
                    if line.startswith('READY:'):port=int(line.split(':',1)[1])
            selector.close()
            if not token or not port:raise RuntimeError('Diagnostic sidecar handshake timed out')
            for name,f,b,overrides in variants:
                params={**common,**overrides,'front':str(f),'back':str(b),'out':str(out/(name+'.mp4'))}
                request=urllib.request.Request(f'http://127.0.0.1:{port}/export?'+urllib.parse.urlencode(params),headers={'X-Fusion-UI-Token':token})
                try:
                    with urllib.request.urlopen(request,timeout=120) as response:result=json.load(response)
                except urllib.error.HTTPError as error:
                    raise RuntimeError(error.read().decode()) from None
                if result.get('status')!='completed':raise RuntimeError(str(result))
                frame(out/(name+'.mp4'),name+'.png',1280,640,0)
                image=cv2.imread(str(out/(name+'.png')))
                # Exactly 180 degrees in equirectangular space: no interpolation.
                cv2.imwrite(str(out/(name+'-heading180.png')),cv2.hconcat([image[:,640:],image[:,:640]]))
                manifest['variants'].append({'name':name,'parameters':params,'output':probe(out/(name+'.mp4'))})
                print('Captured '+name,flush=True)
        finally:
            child.terminate()
            try:child.wait(timeout=5)
            except subprocess.TimeoutExpired:child.kill();child.wait()
    (out/'manifest.json').write_text(json.dumps(manifest,indent=2))
    rows=[];seams=[]
    for label,file in [('GoPro reference MP4',out/'reference.png')]+[(entry['name'],out/(entry['name']+'-heading180.png')) for entry in manifest['variants']]:
        image=cv2.imread(str(file));header=np.zeros((32,1280,3),np.uint8)
        cv2.putText(header,label,(12,23),cv2.FONT_HERSHEY_SIMPLEX,.65,(255,255,255),1,cv2.LINE_AA)
        rows.append(cv2.vconcat([header,image]))
        # Same displayed regions after the explicit heading shift. These are
        # visual comparison crops, not proof of registered geometric error.
        crops=cv2.hconcat([image[220:560,100:420],image[220:560,780:1100]])
        seams.append(cv2.vconcat([header[:,:640],crops]))
    cv2.imwrite(str(out/'comparison.jpg'),cv2.vconcat(rows),[cv2.IMWRITE_JPEG_QUALITY,92])
    cv2.imwrite(str(out/'seams.jpg'),cv2.vconcat(seams),[cv2.IMWRITE_JPEG_QUALITY,94])
    print(str(out/'manifest.json'),flush=True)


if __name__=='__main__':main()
