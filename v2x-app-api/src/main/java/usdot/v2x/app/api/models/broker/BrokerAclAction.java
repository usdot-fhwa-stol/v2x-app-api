package usdot.v2x.app.api.models.broker;

/**
 * What an MQTT broker ACL rule applies to.
 */
public enum BrokerAclAction {
    /** Publishing to matching topics. */
    PUBLISH,
    /** Subscribing to matching filters and receiving messages on matching topics. */
    SUBSCRIBE,
    /** Both publishing and subscribing. */
    ALL
}
