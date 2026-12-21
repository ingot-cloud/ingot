package com.ingot.cloud.file;

import java.util.List;
import com.ingot.framework.gateway.rule.client.model.EndpointPattern;
import com.ingot.framework.gateway.rule.client.ratelimit.model.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class FilePolicyValidationTest {
    @Test
    void missingEmptyAndInvalidGroupsCannotRemoveAnActiveRateRule() {
        var rule = RateLimitRule.builder().enabled(true).groupCode("files").code("avatar").qps(1).build();
        var group = EndpointGroup.builder().code("files").enabled(true).patternList(List.of()).build();
        var snapshot = new RateLimitSnapshot(List.of(rule), List.of(group), 1);
        assertThrows(FileFailure.class, () -> FilePoliciesAtEntry.validate(snapshot));
        group.setPatternList(List.of(EndpointPattern.of("/file/{", "POST")));
        assertThrows(FileFailure.class, () -> FilePoliciesAtEntry.validate(snapshot));
        group.setPatternList(List.of(EndpointPattern.of("/file/**", "ANY")));
        group.setEnabled(false);
        assertThrows(FileFailure.class, () -> FilePoliciesAtEntry.validate(snapshot));
        group.setEnabled(true);
        assertDoesNotThrow(() -> FilePoliciesAtEntry.validate(snapshot));
        assertDoesNotThrow(() -> FilePoliciesAtEntry.validate(RateLimitSnapshot.empty()));
    }
}
