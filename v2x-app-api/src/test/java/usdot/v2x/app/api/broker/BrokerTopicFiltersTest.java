package usdot.v2x.app.api.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class BrokerTopicFiltersTest {

    @ParameterizedTest
    @ValueSource(strings = { "#", "+", "a/b/c", "a/+/c", "a/#", "+/+/#", "/a", "a//b", "a/",
            "vehicles/${username}/#", "c/${clientid}-x/+", "$SYS/#" })
    void acceptsValidAclFilters(String filter) {
        assertEquals(filter, BrokerTopicFilters.validateAclFilter(filter));
    }

    @ParameterizedTest
    @ValueSource(strings = { "a/#/b", "a/b#", "a+/b", "a/+b", "$share/g/a", "$SHARE/g/#", "a/${user}",
            "a/${username", "a\u0000b" })
    void rejectsInvalidAclFilters(String filter) {
        assertThrows(IllegalArgumentException.class, () -> BrokerTopicFilters.validateAclFilter(filter));
    }

    @ParameterizedTest
    @ValueSource(strings = { "", })
    void rejectsEmptyFilters(String filter) {
        assertThrows(IllegalArgumentException.class, () -> BrokerTopicFilters.validateAclFilter(filter));
        assertThrows(IllegalArgumentException.class, () -> BrokerTopicFilters.validateAclFilter(null));
    }

    @ParameterizedTest
    @ValueSource(strings = { "TIM/#", "a/+/c", "x" })
    void acceptsPolicyFilters(String filter) {
        assertEquals(filter, BrokerTopicFilters.validatePolicyFilter(filter));
    }

    @ParameterizedTest
    @ValueSource(strings = { "a/${username}", "a/#/b", "$share/g/a" })
    void rejectsPolicyFiltersWithVariablesOrBadWildcards(String filter) {
        assertThrows(IllegalArgumentException.class, () -> BrokerTopicFilters.validatePolicyFilter(filter));
    }

    @ParameterizedTest
    @ValueSource(strings = { "a/+", "#", "a/#" })
    void topicNamesHaveNoWildcards(String topic) {
        assertThrows(IllegalArgumentException.class, () -> BrokerTopicFilters.validateTopicName(topic));
    }

    @ParameterizedTest
    @ValueSource(ints = { 1024, 1025 })
    void limitsLength(int length) {
        String filter = "a".repeat(length);
        if (length <= BrokerTopicFilters.MAX_LENGTH) {
            assertEquals(filter, BrokerTopicFilters.validateAclFilter(filter));
        } else {
            assertThrows(IllegalArgumentException.class, () -> BrokerTopicFilters.validateAclFilter(filter));
        }
    }
}
