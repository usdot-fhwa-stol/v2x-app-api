package usdot.v2x.app.api.etx.registration;

import reactor.core.publisher.Mono;
import usdot.v2x.app.api.config.etx.EtxProperties;

/**
 * Fetches ETX ACL rules for the app. This is a helper, not a separate rule
 * type: it holds the code that {@code GET /prd/v2/acl-rules} already used, so
 * the v3 endpoint can call the same code.
 * <p>
 * An ACL (access control list) rule is what a broker uses to decide what a
 * device may do over MQTT. Each rule has:
 * <ul>
 * <li>{@code publish}: topic patterns the device may publish to;</li>
 * <li>{@code subscribe}: topic patterns it may subscribe to;</li>
 * <li>{@code subscribeLimit}: the most subscriptions it may hold at once;</li>
 * <li>{@code publishRateLimit}: the most messages it may publish per second.</li>
 * </ul>
 * Topic patterns use {@code |} for alternatives within a level and
 * {@code *}/{@code +}/{@code #} as wildcards, for example
 * {@code vzimp/1/GeoRelevance/*}{@code /*}{@code /Public/j2735_gr|j2735/BSM|TIM/*}.
 * The app reads the rules to know which topics to publish and subscribe to.
 * <p>
 * Where the rules come from depends on the provider:
 * <ul>
 * <li><b>ETX:</b> the vendor's device roles from Thingspace
 * ({@code /api/v1/device-roles/vendor}), with the optional subscribe filter
 * ({@code etx.acl-rules.subscribe-filter}) applied. This API stores nothing;
 * the Thingspace JSON is passed through unchanged, which is why the result is
 * an untyped {@code Object}.</li>
 * <li><b>NMI, AV and other providers:</b> there is no Thingspace, so the rules
 * are stored in this API and served as
 * {@link usdot.v2x.app.api.models.dto.provider.MobileAclRuleResponse}, which
 * has the same fields plus the geohash settings.</li>
 * </ul>
 * The v2 ETX API is unchanged. {@code GET /prd/v2/acl-rules} and
 * {@code GET /prd/v3/providers/etx/acl-rules} both call {@link #fetch}, so they
 * always return the same result (checked by {@code EtxAclRulesParityTest}).
 * The v3 path only lets the app read every provider's rules the same way. See
 * {@code docs/design/mqtt-providers.md}, sections 4 and 5.2.
 */
public final class EtxAclRules {

    private EtxAclRules() {
    }

    /**
     * @return the caller's ETX ACL rules, filtered when the subscribe filter is
     *         enabled
     */
    public static Mono<Object> fetch(RegistrationApi registrationApi, EtxProperties etxProperties) {
        Mono<Object> deviceRoles = registrationApi.getDeviceRoles();
        EtxProperties.SubscribeFilter subscribeFilter = etxProperties.getAclRules().getSubscribeFilter();
        if (subscribeFilter.isEnabled()) {
            return deviceRoles.map(aclRules -> AclRulesFilter.filterSubscribeTopics(aclRules, subscribeFilter));
        }
        return deviceRoles;
    }
}
