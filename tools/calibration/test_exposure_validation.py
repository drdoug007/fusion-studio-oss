import unittest
import numpy as np
from validate_exposure import exposure_error

class ExposureTest(unittest.TestCase):
    def test_matched_brightness_compensation_improves_and_reports_clipping(self):
        front=np.array([80.,100.,120.]);back=front*.75
        before=exposure_error(front,back,1,1)
        after=exposure_error(front,back,.9,1.2)
        self.assertLess(after['medianAbsLogRatio'],1e-12)
        self.assertGreater(before['medianAbsLogRatio'],.28)
        self.assertEqual(exposure_error(np.array([]),np.array([]),1,1)['count'],0)
        self.assertEqual(exposure_error(np.array([219.]),np.array([219.]),1,1.2)['clippedFraction'],1)
