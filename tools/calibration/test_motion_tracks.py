import unittest
import cv2
import numpy as np
from collect_motion_tracks import region_mask, distributed_corners, track, merge_observations


class MotionTrackTest(unittest.TestCase):
    def test_regions_reject_invalid_polygons_and_exclude_outside_pixels(self):
        mask=region_mask((100,100),[[[.25,.25],[.75,.25],[.75,.75],[.25,.75]]])
        self.assertEqual(mask[50,50],255)
        self.assertEqual(mask[10,10],0)
        for invalid in [[[[0,0],[1,1]]],[[[-1,0],[0,1],[1,0]]],[[[0,0],[1,1],[np.nan,1]]]]:
            with self.assertRaises(ValueError):region_mask((100,100),invalid)

    def test_cell_quota_and_forward_backward_tracking(self):
        rng=np.random.default_rng(42)
        gray=cv2.GaussianBlur(rng.integers(0,256,(240,240),dtype=np.uint8),(3,3),0)
        mask=np.zeros_like(gray);mask[20:220,20:220]=255
        points=distributed_corners(gray,mask,grid=4,per_cell=5)
        self.assertLessEqual(len(points),80)
        self.assertGreater(len(points),40)
        moved=cv2.warpAffine(gray,np.array([[1.,0.,3.],[0.,1.,-2.]]),(240,240))
        a,b=track(gray,moved,points)
        self.assertGreater(len(a),30)
        np.testing.assert_allclose(np.median(b-a,axis=0),[3,-2],atol=.1)

    def test_empty_masks_do_not_create_tracks(self):
        gray=np.zeros((100,100),np.uint8)
        points=distributed_corners(gray,region_mask(gray.shape,[]))
        self.assertEqual(len(points),0)
        a,b=track(gray,gray,points)
        self.assertEqual(a.shape,(0,2))
        self.assertEqual(b.shape,(0,2))

    def test_merge_requires_matching_sources_and_distinct_intervals(self):
        header={'frameRate':30,'sourceFrameSize':[100,100],'metadataFingerprint':'fixed','sourceFiles':{'front':'f','back':'b'}}
        a=dict(header,observations=[{'startFrame':10,'baselineFrames':3}])
        b=dict(header,observations=[{'startFrame':20,'baselineFrames':3}])
        self.assertEqual(len(merge_observations(a,b)),2)
        with self.assertRaises(ValueError):merge_observations(a,a)
        with self.assertRaises(ValueError):merge_observations(a,dict(b,metadataFingerprint='different'))
