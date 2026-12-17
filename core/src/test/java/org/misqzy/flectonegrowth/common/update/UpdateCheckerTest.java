package org.misqzy.flectonegrowth.common.update;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class UpdateCheckerTest {

    @Test
    void ignoresPreReleaseAndNonSemverTags() {
        String json = """
                [
                  {"name": "v0.4.0-beta.1"},
                  {"name": "v0.4.0-rc.2"},
                  {"name": "nightly-2026"},
                  {"name": "V0.3.2"},
                  {"name": "v0.3.1"},
                  {"name": "0.2.10"}
                ]
                """;
        assertEquals("0.3.2", UpdateChecker.highestTag(json));
    }

    @Test
    void returnsNullWhenOnlyPreReleasesExist() {
        String json = """
                [
                  {"name": "v1.0.0-alpha.1"},
                  {"name": "v1.0.0-SNAPSHOT"}
                ]
                """;
        assertNull(UpdateChecker.highestTag(json));
    }
}
