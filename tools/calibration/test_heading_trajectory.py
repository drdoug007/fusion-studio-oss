import unittest
import numpy as np
from scipy.spatial.transform import Rotation
from measure_heading_trajectory import fit_pose, trajectory


class HeadingTrajectoryTest(unittest.TestCase):
    def test_only_initial_heading_is_removed(self):
        poses={t:Rotation.from_euler('xyz',[.1,.2,-.1]).as_matrix() for t in [0,10,20]}
        samples=[]
        for time in poses:
            q=Rotation.from_euler('y',.7+time*.01)*Rotation.from_matrix(poses[time])
            x,y,z,w=q.as_quat();samples.append({'requestedTime':time,'sampleTime':time,'wxyz':[w,x,y,z]})
        result=trajectory(poses,{'candidates':[{'samples':samples}]})
        self.assertAlmostEqual(result['frames'][0]['orientationErrorDeg'],0,places=6)
        self.assertAlmostEqual(result['frames'][2]['orientationErrorDeg'],np.degrees(.2),places=6)
        self.assertAlmostEqual(result['frames'][2]['headingResidualDeg'],-np.degrees(.2),places=6)
        self.assertLess(result['frames'][2]['upErrorDeg'],1e-5)
        with self.assertRaises(ValueError):trajectory({10:poses[10]},{'candidates':[{'samples':samples}]})

    def test_optical_pose_requires_balanced_independent_lens_support(self):
        rng=np.random.default_rng(42)
        body=rng.normal(size=(160,3));body/=np.linalg.norm(body,axis=1)[:,None]
        truth=Rotation.from_euler('xyz',[.2,.7,-.3])
        world=truth.apply(body);labels=np.repeat([False,True],80)
        pose=fit_pose(body,world,labels)
        self.assertTrue(pose['supported'],pose['reasons'])
        self.assertLess((Rotation.from_matrix(pose['bodyToReferenceMatrix']).inv()*truth).magnitude(),1e-7)
        with self.assertRaises(ValueError):fit_pose(body,world,np.zeros(160,bool))
