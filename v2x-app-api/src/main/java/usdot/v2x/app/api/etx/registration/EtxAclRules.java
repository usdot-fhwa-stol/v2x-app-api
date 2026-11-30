package usdot.v2x.app.api.etx.registration;

import reactor.core.publisher.Mono;
import usdot.v2x.app.api.config.etx.EtxProperties;

/**
 * ETX ACL rules as served to the app: the vendor's device roles from
 * Thingspace, with the optional subscribe filter applied. Shared by
 * {@code GET /prd/v2/acl-rules} and {@code GET /prd/v3/providers/etx/acl-rules}
 * so both always return the same result.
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
