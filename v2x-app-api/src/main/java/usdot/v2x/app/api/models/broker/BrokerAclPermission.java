package usdot.v2x.app.api.models.broker;

/**
 * Whether an MQTT broker ACL rule grants or refuses access. A matching DENY
 * always wins over a matching ALLOW.
 */
public enum BrokerAclPermission {
    ALLOW,
    DENY
}
