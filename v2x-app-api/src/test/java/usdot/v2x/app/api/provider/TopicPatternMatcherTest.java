package usdot.v2x.app.api.provider;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class TopicPatternMatcherTest {

    private static boolean covers(String acl, String topic) {
        return TopicPatternMatcher.covers(acl, topic, "@");
    }

    @Test
    void literalLevelsMustMatch() {
        assertTrue(covers("PSM/unsigned/J2735/DDOT/@", "PSM/unsigned/J2735/DDOT/@"));
        assertFalse(covers("PSM/unsigned/J2735/DDOT/@", "BSM/unsigned/J2735/DDOT/@"));
        assertFalse(covers("PSM/unsigned/J2735/DDOT/@", "PSM/unsigned/J2735/DDOT"));
        assertFalse(covers("PSM/unsigned/J2735/DDOT", "PSM/unsigned/J2735/DDOT/@"));
    }

    @Test
    void topicAlternativesMustAllBeAllowed() {
        assertTrue(covers("v1/g32/@/20|32", "v1/g32/@/32"));
        assertTrue(covers("MAP/unsigned/J2735/DDOT|Raven/@", "MAP/unsigned/J2735/Raven|DDOT/@"));
        assertFalse(covers("v1/g32/@/20|32", "v1/g32/@/31"));
        assertFalse(covers("MAP/unsigned/J2735/DDOT/@", "MAP/unsigned/J2735/DDOT|Raven/@"));
    }

    @Test
    void singleLevelWildcardsAllowOneLevelButNotTheGeohash() {
        assertTrue(covers("MAP/unsigned/J2735/+/@", "MAP/unsigned/J2735/DDOT|Raven/@"));
        assertTrue(covers("vzimp/1/*/@", "vzimp/1/+/@"));
        assertFalse(covers("v1/g32/+/18", "v1/g32/@/18"));
        assertFalse(covers("MAP/DDOT/@", "MAP/+/@"));
        assertFalse(covers("MAP/+", "MAP/#"));
    }

    @Test
    void multiLevelWildcardAllowsTheRest() {
        assertTrue(covers("vzimp/1/#", "vzimp/1/GeoRelevance/+/@/TIM"));
        assertTrue(covers("vzimp/1/#", "vzimp/1"));
        assertTrue(covers("#", "anything/@/#"));
        assertFalse(covers("vzimp/2/#", "vzimp/1/x"));
    }

    @Test
    void geohashOnlyMatchesTheRulesSymbol() {
        assertTrue(TopicPatternMatcher.covers("PSM/%", "PSM/%", "%"));
        assertFalse(TopicPatternMatcher.covers("PSM/%", "PSM/@", "%"));
        assertFalse(covers(null, "x"));
        assertFalse(covers("x", null));
    }
}
