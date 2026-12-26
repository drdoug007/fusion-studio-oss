import assert from 'node:assert/strict';
import test from 'node:test';
import { solveSeam, smoothSeam, seamSceneChanged } from '../src/adaptiveSeam.ts';

test('adaptive path avoids a foreground mismatch and stays spatially continuous', () => {
    const width=21,height=32,range=.08,costs=new Float32Array(width*height).fill(.05);
    for(let y=8;y<24;y++) for(let x=6;x<15;x++) costs[y*width+x]=1;
    const path=solveSeam({width,height,costs},range);
    assert.equal(path[0],0);
    assert.equal(path[height-1],0);
    for(let y=8;y<24;y++) assert.ok(Math.abs(path[y])>=.04-1e-8);
    for(let y=1;y<height;y++) assert.ok(Math.abs(path[y]-path[y-1])<=range/10+1e-8);
});

test('scene changes reset smoothing only with enough valid overlap pixels', () => {
    const before=new Uint8Array(100*4),after=new Uint8Array(100*4);
    for(let i=0;i<100;i++) { before[i*4+1]=after[i*4+1]=255; after[i*4+2]=60; }
    assert.ok(seamSceneChanged(before,after));
    assert.ok(!seamSceneChanged(undefined,after));
    for(let i=0;i<100;i++) after[i*4+2]=10;
    assert.ok(!seamSceneChanged(before,after));
    after.fill(0);
    for(let i=0;i<5;i++) { after[i*4+1]=255; after[i*4+2]=200; }
    assert.ok(!seamSceneChanged(before,after));
});

test('flat costs choose center, invalid cells are avoided, unavailable paths fall back', () => {
    const width=9,height=8,costs=new Float32Array(width*height);
    assert.deepEqual([...solveSeam({width,height,costs},.1)],Array(height).fill(0));
    for(let y=1;y<height-1;y++) costs[y*width+4]=Infinity;
    assert.ok([...solveSeam({width,height,costs},.1)].slice(1,-1).every(v=>v!==0));
    costs.fill(Infinity);
    assert.deepEqual([...solveSeam({width,height,costs},.1)],Array(height).fill(0));
    assert.throws(()=>solveSeam({width:8,height,costs},.1),/Invalid/);
});

test('smoothing is independent of paused redraws, rate limited, and resets after seeking', () => {
    const zero=new Float32Array(8),target=new Float32Array(8).fill(.08);
    const start=smoothSeam(zero,0);
    assert.equal(smoothSeam(target,0,start),start);
    const next=smoothSeam(target,.1,start);
    assert.ok(next.offsets[0]>0 && next.offsets[0]<=.1*2*Math.PI/180+1e-8);
    assert.deepEqual([...smoothSeam(target,10,next).offsets],[...target]);
    assert.deepEqual([...smoothSeam(zero,0,next).offsets],[...zero]);
    assert.throws(()=>smoothSeam(new Float32Array([NaN]),1),/Invalid/);
});
