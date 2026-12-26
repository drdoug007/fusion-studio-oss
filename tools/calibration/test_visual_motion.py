import unittest
import numpy as np
from scipy.spatial.transform import Rotation
from validate_visual_motion import rotation_fit, integrate, frame_interval


class VisualMotionTest(unittest.TestCase):
    def test_intervals_use_actual_frame_grid(self):
        start,end,index=frame_interval(30,30000/1001,15)
        self.assertEqual(index,899)
        self.assertAlmostEqual(start,899*1001/30000)
        self.assertAlmostEqual(end-start,.5005)

    def test_ray_fit_recovers_camera_delta_with_moving_outliers(self):
        rng=np.random.default_rng(7)
        a=rng.normal(size=(120,3));a/=np.linalg.norm(a,axis=1)[:,None]
        camera=Rotation.from_euler('xyz',[.04,-.03,.02])
        # A fixed world feature changes body coordinates by inverse camera motion.
        b=camera.inv().apply(a);b[:25]=rng.normal(size=(25,3));b[:25]/=np.linalg.norm(b[:25],axis=1)[:,None]
        row,keep,error=rotation_fit(a,b)
        self.assertLess((Rotation.from_matrix(row).inv()*camera).magnitude(),1e-8)
        self.assertEqual(int(keep.sum()),95)
        self.assertLess(error[keep].max(),1e-5)

    def test_body_rate_integration_order_and_signed_channels(self):
        t=np.arange(0,1.001,.001)
        gyro=np.column_stack([t,np.full(len(t),.1),np.full(len(t),.2),np.full(len(t),-.3)])
        result=integrate(gyro,.1,.6,[[2,-3,-1],[1,2,3]])
        np.testing.assert_allclose(result.as_rotvec(),[[.1,.15,-.05],[.05,.1,-.15]],atol=1e-10)
        with self.assertRaises(ValueError):integrate(gyro,-.1,.6,[[1,2,3]])

    def test_rejects_insufficient_tracks(self):
        with self.assertRaises(ValueError):rotation_fit(np.eye(3),np.eye(3))

    def test_invalid_rays_keep_original_track_indices(self):
        rng=np.random.default_rng(4)
        a=rng.normal(size=(30,3));a/=np.linalg.norm(a,axis=1)[:,None]
        b=a.copy();a[3]=np.nan
        _,keep,error=rotation_fit(a,b)
        self.assertEqual(len(keep),30)
        self.assertFalse(keep[3])
        self.assertTrue(np.isnan(error[3]))
        self.assertEqual(int(keep.sum()),29)
