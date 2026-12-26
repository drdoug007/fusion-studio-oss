import unittest
import json
import tempfile
from pathlib import Path
import numpy as np
from scipy.spatial.transform import Rotation
from validate_bearing_motion import unit, skew, depths, pose_from_essential, separation_fit, rank_gyro, frozen_selection


def scene(seed=14, planar=False, translation=True, outliers=0):
    rng=np.random.default_rng(seed)
    points=np.column_stack([rng.uniform(-5,5,220),rng.uniform(-4,4,220),rng.uniform(3,14,220)])
    if planar:points[:,2]=6
    r=Rotation.from_euler('xyz',[.04,-.07,.03]).as_matrix()
    t=np.array([.5,-.15,.12]) if translation else np.zeros(3)
    a=unit(points);b=unit(points@r.T+t)
    # Subpixel-equivalent bearing noise with a separately moving feature population.
    b=unit(b+rng.normal(0,.00015,b.shape))
    if outliers:b[:outliers]=unit(rng.normal(size=(outliers,3)))
    return a,b,r,t


class BearingMotionTest(unittest.TestCase):
    def test_new_collection_preserves_frozen_axes_and_timing_without_new_scores(self):
        rows=[{'supported':True,'start':time,'training':flag} for time,flag in [(10,True),(45,True),(60,False)]]
        with tempfile.TemporaryDirectory() as directory:
            path=Path(directory)/'selection.json'
            path.write_text(json.dumps({'gyroRanking':[{'axes':[2,-3,-1],'gyroTimeShiftSec':-.04,'trainingRmsDeg':.25}]}))
            ranked,support=frozen_selection(rows,path)
        self.assertEqual(ranked[0]['axes'],[2,-3,-1])
        self.assertEqual(ranked[0]['gyroTimeShiftSec'],-.04)
        self.assertNotIn('trainingRmsDeg',ranked[0])
        self.assertEqual(support['trainingEpochs'],2)
        self.assertEqual(support['validationEpochs'],1)

    def test_spherical_cheirality_including_rear_hemisphere(self):
        rng=np.random.default_rng(42)
        points=unit(rng.normal(size=(100,3)))*rng.uniform(3,10,(100,1))
        r=Rotation.from_rotvec([.1,-.05,.03]).as_matrix();t=np.array([.3,.1,-.2])
        a=unit(points);b=unit(points@r.T+t)
        rr,tt=pose_from_essential(skew(t)@r,a,b)
        self.assertLess((Rotation.from_matrix(rr).inv()*Rotation.from_matrix(r)).magnitude(),1e-8)
        self.assertGreater(tt@unit(t),.99999)
        da,db=depths(a,b,rr,tt)
        self.assertTrue(np.all((da>0)&(db>0)))

    def test_translation_separation_recovers_rotation_with_outliers(self):
        a,b,r,t=scene(outliers=35)
        result=separation_fit(a,b,iterations=600)
        self.assertTrue(result['supported'],result['reasons'])
        error=np.degrees((Rotation.from_matrix(result['cameraDeltaMatrix'])*Rotation.from_matrix(r)).magnitude())
        self.assertLess(error,.15)
        self.assertGreater(np.dot(result['translationDirectionInSecondBody'],unit(t)),.98)
        self.assertGreater(result['heldOutInlierFraction'],.6)

    def test_planar_scene_is_rejected(self):
        a,b,_,_=scene(planar=True)
        result=separation_fit(a,b,iterations=350)
        self.assertFalse(result['supported'])
        self.assertIn('homography-dominated scene (planar or rotation-only ambiguity)',result['reasons'])

    def test_rotation_only_scene_does_not_invent_supported_translation(self):
        a,b,_,_=scene(translation=False)
        result=separation_fit(a,b,iterations=350)
        self.assertFalse(result['supported'])
        self.assertTrue(any('parallax' in reason or 'homography' in reason for reason in result['reasons']))

    def test_insufficient_tracks_and_temporal_support_are_rejected(self):
        with self.assertRaises(ValueError):separation_fit(np.eye(3),np.eye(3))
        ranked,support=rank_gyro([],np.zeros((2,4)))
        self.assertEqual(ranked,[])
        self.assertEqual(support['trainingIntervals'],0)

    def test_adjacent_windows_do_not_count_as_independent_training_epochs(self):
        rows=[{'supported':True,'start':time,'training':True} for time in [30,30.5,31]]
        rows += [{'supported':True,'start':time,'training':False} for time in [180,375]]
        ranked,support=rank_gyro(rows,np.zeros((2,4)))
        self.assertEqual(ranked,[])
        self.assertEqual(support['trainingIntervals'],3)
        self.assertEqual(support['trainingEpochs'],1)
