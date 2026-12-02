package usdot.v2x.app.api.etx.registration;

import reactor.core.publisher.Mono;
import usdot.v2x.app.api.config.etx.EtxProperties;

/**
 * ETX ACL rules as served to the app.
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
 * For ETX the rules are the vendor's device roles from Thingspace
 * ({@code /api/v1/device-roles/vendor}), with the optional subscribe filter
 * ({@code etx.acl-rules.subscribe-filter}) applied. Other providers' rules are
 * stored in this API in the same shape; see
 * {@code docs/design/mqtt-providers.md}, sections 4 and 5.2.
 * <p>
 * Shared by {@code GET /prd/v2/acl-rules} and
 * {@code GET /prd/v3/providers/etx/acl-rules} so both always return the same
 * result.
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
