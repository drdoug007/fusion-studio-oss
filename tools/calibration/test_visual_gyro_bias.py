import unittest
import numpy as np
from fit_visual_gyro_bias import fit_bias, integrate_rates


class VisualGyroBiasTest(unittest.TestCase):
    def test_epoch_balance_prevents_duplicate_baselines_dominating_the_fit(self):
        axes=np.array([1,2,3]);segments=[]
        for i in range(5):
            rates=np.tile([.1,.2,-.1],(100,1))
            true_bias=np.array([.005,-.003,.002])+i*.0004
            segments.append({'time':i*30,'end':i*30+.5,'epoch':i,'training':i<4,'rates':rates,'dt':.005,
                'truth':integrate_rates(rates,.005,axes,true_bias)})
        before=fit_bias(segments,axes,True)
        after=fit_bias(segments+[dict(segments[0]) for _ in range(6)],axes,True)
        np.testing.assert_allclose(before['rawBiasRadSec'],after['rawBiasRadSec'],atol=1e-7)

    def test_bias_uses_training_only_and_recovers_known_offset(self):
        axes=np.array([2,-3,-1]);bias=np.array([.008,-.006,.004]);segments=[]
        for i in range(5):
            t=np.arange(100)*.005
            rates=np.column_stack([.1*np.sin(t+i),.2*np.cos(t+i),np.full(100,.03*i)])
            segments.append({'time':i*30,'end':i*30+.5,'epoch':i,'training':i<3,'rates':rates+bias,'dt':.005,
                'truth':integrate_rates(rates,.005,axes,np.zeros(3))})
        result=fit_bias(segments,axes)
        np.testing.assert_allclose(result['rawBiasRadSec'],bias,atol=1e-5)
        self.assertTrue(result['locallySupported'],result['reasons'])
        segments[-1]['truth']=integrate_rates(segments[-1]['rates'],.005,axes,np.ones(3)*.1)
        changed=fit_bias(segments,axes)
        np.testing.assert_allclose(changed['rawBiasRadSec'],result['rawBiasRadSec'],atol=1e-10)
