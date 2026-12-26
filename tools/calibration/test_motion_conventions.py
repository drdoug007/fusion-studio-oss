import itertools
import unittest
import numpy as np
from scipy.spatial.transform import Rotation
from validate_motion_conventions import kinematic_scores,reference_errors,reference_acceptance,validate_frozen_bias

class MotionConventionTest(unittest.TestCase):
    def test_bias_comparison_requires_matching_independent_local_support(self):
        chosen={'axes':[2,-3,-1],'gyroTimeShiftSec':-.04}
        motion={'rawGyroBiasRadSec':[.01,-.002,.008]}
        report=dict(chosen,locallySupported=True,selectedAxes=chosen['axes'],rawBiasRadSec=motion['rawGyroBiasRadSec'])
        np.testing.assert_allclose(validate_frozen_bias(motion,chosen,report),motion['rawGyroBiasRadSec'])
        with self.assertRaises(ValueError):validate_frozen_bias(motion,chosen)
        with self.assertRaises(ValueError):validate_frozen_bias(motion,chosen,dict(report,locallySupported=False))
        with self.assertRaises(ValueError):validate_frozen_bias(motion,chosen,dict(report,rawBiasRadSec=[0,0,0]))
    def test_reference_gate_rejects_tilt_only_improvement_missing_times_and_nonfinite_error(self):
        old=[{'time':t,'orientationErrorDeg':10,'upErrorDeg':5} for t in [0,180,375]]
        new=[{'time':t,'orientationErrorDeg':8,'upErrorDeg':1} for t in [0,180,375]]
        self.assertTrue(reference_acceptance(old,new)['passed'])
        self.assertFalse(reference_acceptance(old,new[:2])['passed'])
        new[1]['orientationErrorDeg']=11
        self.assertFalse(reference_acceptance(old,new)['passed'])
        new[1]['orientationErrorDeg']=float('nan')
        self.assertFalse(reference_acceptance(old,new)['passed'])
    def test_imu_selection_recovers_signed_axes_from_independent_rotating_gravity(self):
        t=np.arange(0,91,.01)
        rotations=Rotation.from_euler('xyz',np.column_stack([.6*np.sin(.7*t),.7*np.sin(.3*t),.5*np.cos(.8*t)]))
        up=rotations.inv().apply(np.tile([0.,1.,0.],(len(t),1)))*9.80665
        w=(rotations[:-1].inv()*rotations[1:]).as_rotvec()/.01
        w=np.vstack([w,w[-1]])
        # Polar accel channels (-2,3,1), axial gyro channels (2,-3,-1).
        accel=np.column_stack([t,up[:,2],-up[:,0],up[:,1]])
        gyro=np.column_stack([t,-w[:,2],w[:,0],-w[:,1]])
        candidates=[{'axes':[a*s,b*u,c*v]} for a,b,c in itertools.permutations([1,2,3]) for s,u,v in itertools.product([-1,1],repeat=3)]
        ranked=kinematic_scores(gyro,accel,candidates,[-2,3,1])
        self.assertEqual(ranked[0]['axes'],[2,-3,-1])
        self.assertLess(ranked[0]['trimmedRmsRadSec'],ranked[1]['trimmedRmsRadSec']*.5)

    def test_reference_comparison_removes_only_one_initial_heading(self):
        poses={t:Rotation.from_euler('xyz',[.1+t*.0001,.2,-.1]).as_matrix() for t in [0,180,375]}
        heading=Rotation.from_euler('y',.7)
        samples=[]
        for t,pose in poses.items():
            predicted=heading*Rotation.from_matrix(pose)
            if t==180:predicted=Rotation.from_euler('x',.2)*predicted
            x,y,z,w=predicted.as_quat()
            samples.append({'requestedTime':t,'sampleTime':t,'wxyz':[w,x,y,z]})
        result=reference_errors({'axes':[2,-3,-1],'samples':samples},poses)
        self.assertLess(result['frames'][0]['orientationErrorDeg'],1e-6)
        self.assertGreater(result['frames'][1]['orientationErrorDeg'],10)
        self.assertLess(result['frames'][2]['orientationErrorDeg'],1e-6)
