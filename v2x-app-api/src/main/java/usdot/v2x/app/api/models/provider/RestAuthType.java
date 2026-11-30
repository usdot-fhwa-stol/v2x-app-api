package usdot.v2x.app.api.models.provider;

/**
 * How the server-side REST proxy authenticates to a provider's REST API. A
 * provider with no auth type is called without credentials.
 */
public enum RestAuthType {
    /** HTTP Basic with the REST username and secret. */
    BASIC,
    /** The REST secret sent in the configured API key header. */
    API_KEY,
    /** The REST secret sent as a static bearer token. */
    BEARER,
    /** OAuth2 client credentials grant against the configured token URL. */
    OAUTH2_CLIENT_CREDENTIALS
}
