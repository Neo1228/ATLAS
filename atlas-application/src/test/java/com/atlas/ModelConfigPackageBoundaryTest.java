package com.atlas;

import static org.assertj.core.api.Assertions.assertThat;

import com.atlas.admission.config.AdmissionExpirySweepPolicy;
import com.atlas.admission.config.AdmissionLimits;
import com.atlas.ai.config.LlmCircuitSettings;
import com.atlas.order.config.ExpirySweepPolicy;
import com.atlas.order.config.ReturnPolicy;
import com.atlas.order.model.ReturnRecommendationDecision;
import com.atlas.order.service.impl.ReturnRecommendationRules;
import org.junit.jupiter.api.Test;

class ModelConfigPackageBoundaryTest {
    @Test
    void configPoliciesLiveInConfigPackages() {
        assertThat(LlmCircuitSettings.class.getPackageName()).isEqualTo("com.atlas.ai.config");
        assertThat(AdmissionLimits.class.getPackageName()).isEqualTo("com.atlas.admission.config");
        assertThat(AdmissionExpirySweepPolicy.class.getPackageName()).isEqualTo("com.atlas.admission.config");
        assertThat(ReturnPolicy.class.getPackageName()).isEqualTo("com.atlas.order.config");
        assertThat(ExpirySweepPolicy.class.getPackageName()).isEqualTo("com.atlas.order.config");
    }

    @Test
    void modelContainsOnlyStateAndValueTypes() {
        assertThat(ReturnRecommendationDecision.class.getPackageName()).isEqualTo("com.atlas.order.model");
        assertThat(ReturnRecommendationDecision.class.isEnum()).isTrue();
    }

    @Test
    void behaviorRulesLiveInServiceImpl() {
        assertThat(ReturnRecommendationRules.class.getPackageName())
                .isEqualTo("com.atlas.order.service.impl");
        assertThat(ReturnRecommendationRules.class.isRecord()).isTrue();
    }
}
