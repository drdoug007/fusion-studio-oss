import unittest
import numpy as np
from scipy.spatial.transform import Rotation
from validate_projection import Hypothesis, acceptance, angles, fit_rotation, lens_rays, poly, reference_rays, score_training, paired_landmarks, matches, append_reviewed, merge_observations

PROFILE = {
    'front': {'polynomial': [1097., -66., 23., -34.], 'centerX': -249., 'centerY': 3.5, 'maxHalfFovDeg': 100},
    'back': {'polynomial': [1096., -68., 24., -35.], 'centerX': -277., 'centerY': 6., 'maxHalfFovDeg': 100},
    'geometry': {key: [value] for key, value in {'CAPW':3104,'CAPH':3000,'CALW':4000,'CALH':3000,'ANGX':-.18,'ANGY':180.003,'ANGZ':.25}.items()},
}

class ProjectionValidationTest(unittest.TestCase):
    def test_merge_selects_only_requested_heldout_frames_and_rejects_conflicts(self):
        a={'schemaVersion':2,'profile':{'fingerprint':'fixed'},'frames':[{'time':0},{'time':315}]}
        b={'schemaVersion':2,'profile':{'fingerprint':'fixed'},'frames':[{'time':180}]}
        self.assertEqual(merge_observations([a,b],'fixed',[180,315]),[{'time':180},{'time':315}])
        for documents,times in (([a,b],[180,375]),([a,b],[180,180]),([a,dict(b,schemaVersion=1)],[180]),([dict(b,profile={'fingerprint':'other'})],[180]),([b,dict(b,frames=[{'time':180,'different':True}])],[180])):
            with self.assertRaises(ValueError):merge_observations(documents,'fixed',times)

    def test_spherical_reference_axes_and_wrap(self):
        rays = reference_rays(np.array([[99.5,49.5],[149.5,49.5],[-.5,49.5],[199.5,49.5],[99.5,-.5]]),200,100)
        np.testing.assert_allclose(rays, [[0,0,1],[1,0,0],[0,0,-1],[0,0,-1],[0,1,0]],atol=1e-12)

    def test_nominal_and_normalized_modes_agree_at_center_and_rim(self):
        uv = np.array([[.5,.5],[.5+.453,.5]])
        for mode in ('nominal','normalized_quartic'):
            ray = lens_rays(uv,False,PROFILE,Hypothesis(mode,mode),2704/2624)
            np.testing.assert_allclose(ray[0],[0,0,1],atol=1e-10)
            self.assertAlmostEqual(np.degrees(np.arccos(ray[1,2])),97.5,places=5)

    def test_current_models_do_not_invert_pixels_beyond_the_selected_radius(self):
        uv=np.array([[.96,.5]])
        for mode in ('nominal','normalized_quartic'):
            self.assertTrue(np.isnan(lens_rays(uv,False,PROFILE,Hypothesis(mode,mode),2704/2624)).all())
        self.assertTrue(np.isfinite(lens_rays(uv,False,PROFILE,Hypothesis('absolute','absolute_capture'),2704/2624)).all())

    def test_absolute_capture_inverse_recovers_known_optical_ray(self):
        angle=.8
        radius=float(poly(np.array(angle),PROFILE['front']['polynomial']))
        uv=np.array([[.5+radius/3104,.5]])
        ray=lens_rays(uv,False,PROFILE,Hypothesis('absolute','absolute_capture'),2704/2624)
        np.testing.assert_allclose(ray[0],[np.sin(angle),0,np.cos(angle)],atol=1e-7)
        center=lens_rays(np.array([[.5,.5]]),True,PROFILE,Hypothesis('back','nominal'),2704/2624)
        np.testing.assert_allclose(center[0],[0,0,-1],atol=1e-10)

    def test_wahba_registration_is_proper_rotation_and_recovers_known_pose(self):
        rng=np.random.default_rng(42)
        source=rng.normal(size=(30,3));source/=np.linalg.norm(source,axis=1,keepdims=True)
        expected=Rotation.from_euler('XYZ',[23,-71,14],degrees=True).as_matrix()
        fit=fit_rotation(source,source@expected)
        self.assertAlmostEqual(np.linalg.det(fit),1.,places=10)
        np.testing.assert_allclose(fit,expected,atol=1e-10)
        self.assertLess(float(np.max(angles(source@fit,source@expected))),1e-10)

    @staticmethod
    def result(error):
        metric={'count':20,'rmsDeg':error,'medianDeg':error*.9,'p90Deg':error*1.1}
        rows=[{'key':f'{seam}-{i}', 'phase':'validation', 'time':3 if i<10 else 6,
               'lens':'front' if i%2 else 'back', 'seam':seam,'errorDeg':error}
              for seam in ('left','right') for i in range(20)]
        return {'scores':{phase:{kind:{seam:dict(metric) for seam in ('left','right')} for kind in ('paired','reference')} for phase in ('training','validation')},
                'referenceRows':rows,'frames':[]}

    def test_gate_requires_improvement_at_both_seams_and_enough_heldout_data(self):
        baseline=self.result(2)
        self.assertTrue(acceptance(self.result(1),baseline)['passed'])
        worse=self.result(1)
        for row in worse['referenceRows']:
            if row['seam']=='right':row['errorDeg']=2.1
        self.assertFalse(acceptance(worse,baseline)['passed'])
        sparse=self.result(1)
        sparse['referenceRows']=sparse['referenceRows'][:3]
        self.assertFalse(acceptance(sparse,baseline)['passed'])
        self.assertFalse(acceptance(baseline,baseline)['passed'])

    def test_gate_rejects_dropping_hard_landmarks_or_one_lens(self):
        baseline=self.result(2)
        candidate=self.result(1)
        candidate['referenceRows'][0]['errorDeg']=None
        self.assertFalse(acceptance(candidate,baseline)['passed'])
        candidate=self.result(1)
        for row in candidate['referenceRows']:row['lens']='front'
        self.assertFalse(acceptance(candidate,baseline)['passed'])

    def test_reference_pairs_use_corner_location_not_descriptor_orientation_id(self):
        lenses=[{'reference':[[100.1,50.2],[200.,60.]]},{'reference':[[100.1,50.2],[300.,70.]]}]
        self.assertEqual(paired_landmarks(lenses),[[0,0]])

    def test_duplicate_orientation_descriptors_do_not_fail_distinct_corner_ratio(self):
        from types import SimpleNamespace
        a=np.eye(3,128,dtype=np.float32)
        b=np.vstack([a[0],a[0],a[1],a[2]])
        pa=[SimpleNamespace(pt=(i*100.,0.)) for i in range(3)]
        pb=[SimpleNamespace(pt=(x,0.)) for x in (0.,0.,100.,200.)]
        linked=matches(a,b,.68,pa,pb)
        self.assertIn((0,0,0.),linked)

    def test_reviewed_points_require_explicit_approval_and_never_inflate_duplicates(self):
        lens={'back':False,'imageSize':[200,100],'uv':[],'reference':[],'ratios':[]}
        point={'id':'manual-1','time':2,'lens':'front','sourceSize':[200,100],'referenceSize':[400,200],
               'sourcePixel':[190,50],'referencePixel':[300,100],'approved':False}
        append_reviewed(lens,[400,200],2,[point])
        self.assertEqual(len(lens['uv']),0)
        point['approved']=True
        append_reviewed(lens,[400,200],2,[point])
        self.assertEqual(len(lens['uv']),1)
        append_reviewed(lens,[400,200],2,[point])
        self.assertEqual(len(lens['uv']),1)
        point['referencePixel']=[350,100]
        with self.assertRaises(ValueError):append_reviewed(lens,[400,200],2,[point])

    def test_candidate_selection_does_not_read_validation_scores(self):
        candidate=self.result(1)
        score=score_training(candidate)
        candidate['scores']['validation']['reference']['left']['rmsDeg']=100
        self.assertEqual(score,score_training(candidate))

if __name__=='__main__':
    unittest.main()
