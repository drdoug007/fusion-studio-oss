import unittest
import numpy as np
from scipy.spatial.transform import Rotation
from resolve_planar_motion import planar_candidates, resolve_pair
from test_bearing_motion import scene


class PlanarMotionTest(unittest.TestCase):
    def test_planar_family_retains_true_rotation(self):
        a,b,r,_=scene(planar=True)
        family=planar_candidates(a,b)
        self.assertTrue(family['supported'],family['reasons'])
        errors=[np.degrees((Rotation.from_matrix(c['cameraDeltaMatrix'])*Rotation.from_matrix(r)).magnitude()) for c in family['candidates']]
        self.assertLess(min(errors),.2)

    def test_other_lens_resolves_a_planar_rotation_branch(self):
        def candidate(angle):return {'cameraDeltaMatrix':Rotation.from_euler('y',angle,degrees=True).as_matrix().tolist()}
        result=resolve_pair([candidate(1),candidate(5)],[candidate(1.05)])
        self.assertTrue(result['supported'])
        self.assertEqual(result['front'],0)
        self.assertLess(result['disagreementDeg'],.1)

    def test_planar_decomposition_is_valid_in_a_rear_facing_body_frame(self):
        a,b,r,_=scene(planar=True)
        q=Rotation.from_euler('y',160,degrees=True).as_matrix()
        family=planar_candidates(a@q.T,b@q.T)
        self.assertTrue(family['supported'],family['reasons'])
        truth=Rotation.from_matrix(q@r@q.T)
        errors=[np.degrees((Rotation.from_matrix(c['cameraDeltaMatrix'])*truth).magnitude()) for c in family['candidates']]
        self.assertLess(min(errors),.2)

    def test_multiple_consistent_but_distinct_branches_are_rejected(self):
        def candidate(angle):return {'cameraDeltaMatrix':Rotation.from_euler('y',angle,degrees=True).as_matrix().tolist()}
        result=resolve_pair([candidate(1),candidate(5)],[candidate(1.05),candidate(5.05)])
        self.assertFalse(result['supported'])
        self.assertEqual(result['reason'],'multiple distinct cross-lens rotation branches')
        self.assertFalse(resolve_pair([],[])['supported'])
