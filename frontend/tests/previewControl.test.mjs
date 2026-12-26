import assert from 'node:assert/strict';
import test from 'node:test';
import { validPreviewChange, applyPreviewTransport } from '../src/previewControl.ts';

const state={timeSec:0,durationSec:2300,ready:true,seeking:false,playing:false,adaptiveSeams:false,adaptiveActive:false,adaptiveAvailable:true};
test('preview controls reject paths, non-booleans, invalid times, and unsupported adaptive mode',()=>{
    for(const patch of [{},{path:'/tmp/other.mp4'},{timeSec:-1},{timeSec:NaN},{timeSec:Infinity},{timeSec:2300},{playing:1},{adaptiveSeams:'true'},[],{timeSec:30,playing:true}])
        assert.ok(!validPreviewChange(patch,state));
    for(const patch of [{timeSec:0},{timeSec:180,playing:false},{playing:true},{adaptiveSeams:true},{adaptiveSeams:false}]) assert.ok(validPreviewChange(patch,state));
    assert.ok(!validPreviewChange({adaptiveSeams:true},{...state,adaptiveAvailable:false}));
    assert.ok(!validPreviewChange({playing:true},{...state,seeking:true}));
    assert.ok(!validPreviewChange({timeSec:1},{...state,ready:false}));
});

const video=()=>({currentTime:0,paused:true,pause(){this.paused=true;},async play(){this.paused=false;}});
test('seeking pauses and applies independent source times; playback and pause affect both',async()=>{
    const front=video(),back=video();
    front.paused=back.paused=false;
    assert.ok(await applyPreviewTransport(front,back,{timeSec:180},[180.1,180.3]));
    assert.equal(front.currentTime,180.1); assert.equal(back.currentTime,180.3);
    assert.ok(front.paused && back.paused);
    assert.ok(await applyPreviewTransport(front,back,{playing:true}));
    assert.ok(!front.paused && !back.paused);
    assert.ok(await applyPreviewTransport(front,back,{playing:false}));
    assert.ok(front.paused && back.paused);
});

test('a decoder play failure pauses both, and invalid source times change neither',async()=>{
    const front=video(),back=video();
    back.play=async()=>{throw new Error('decoder unavailable');};
    assert.equal(await applyPreviewTransport(front,back,{playing:true}),false);
    assert.ok(front.paused && back.paused);
    assert.equal(await applyPreviewTransport(front,back,{timeSec:10},[10,NaN]),false);
    assert.equal(front.currentTime,0); assert.equal(back.currentTime,0);
});
