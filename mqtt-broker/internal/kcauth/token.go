// Package kcauth validates Keycloak access tokens against an in-memory copy of
// Keycloak's signing keys. Validating a token never uses the network or the disk.
package kcauth

import (
	"errors"
	"regexp"
	"slices"
	"time"

	"github.com/golang-jwt/jwt/v5"
)

// ClientID is the Keycloak client whose tokens the broker accepts. It is the
// required audience and authorized party, and it defines the broker roles.
const ClientID = "v2x-mb"

// Reasons for refusing a token, as reported in logs and metrics.
const (
	ReasonInvalid     = "jwt_invalid"
	ReasonExpired     = "jwt_expired"
	ReasonBadAudience = "jwt_bad_audience"
	ReasonBadClient   = "jwt_bad_client"
	ReasonUnknownRole = "jwt_unknown_role"
)

// TokenError says why a token was refused. Neither field contains any part of
// the token.
type TokenError struct {
	Reason string // one of the Reason constants
	Detail string
}

func (e *TokenError) Error() string { return e.Reason + ": " + e.Detail }

// Identity is what the broker takes from a valid token.
type Identity struct {
	Subject   string
	Username  string
	Roles     []string // at least one
	ExpiresAt time.Time
}

// Validator checks tokens.
type Validator struct {
	keys   *Keys
	parser *jwt.Parser
}

// NewValidator returns a validator for tokens from the issuer, signed with one of
// the keys.
func NewValidator(issuer string, keys *Keys) *Validator {
	return &Validator{keys: keys, parser: jwt.NewParser(
		jwt.WithValidMethods([]string{"RS256", "RS384", "RS512", "PS256", "PS384", "PS512", "ES256", "ES384", "ES512", "EdDSA"}),
		jwt.WithIssuer(issuer),
		jwt.WithExpirationRequired(),
	)}
}

type claims struct {
	jwt.RegisteredClaims
	Type              string `json:"typ"`
	AuthorizedParty   string `json:"azp"`
	PreferredUsername string `json:"preferred_username"`
	ResourceAccess    map[string]struct {
		Roles []string `json:"roles"`
	} `json:"resource_access"`
}

// Usernames must be safe as one topic level. Keycloak also allows, for example, '+'.
var safeUsername = regexp.MustCompile(`^[A-Za-z0-9_.@:-]{1,128}$`)

// Validate checks everything about a token that doesn't depend on the broker's own
// configuration. The error is always a *TokenError.
func (v *Validator) Validate(token string) (Identity, error) {
	var c claims
	if _, err := v.parser.ParseWithClaims(token, &c, v.keys.key); err != nil {
		return Identity{}, tokenError(err)
	}
	roles := c.ResourceAccess[ClientID].Roles
	switch {
	case c.Type != "Bearer": // Keycloak signs ID tokens ("ID") with the same key
		return Identity{}, &TokenError{ReasonInvalid, "not an access token"}
	case !slices.Contains(c.Audience, ClientID):
		return Identity{}, &TokenError{ReasonBadAudience, "aud does not contain " + ClientID}
	case c.AuthorizedParty != ClientID:
		return Identity{}, &TokenError{ReasonBadClient, "azp is not " + ClientID}
	case c.Subject == "":
		return Identity{}, &TokenError{ReasonInvalid, "no sub"}
	case !safeUsername.MatchString(c.PreferredUsername):
		return Identity{}, &TokenError{ReasonInvalid, "preferred_username is missing or has characters that are unsafe in a topic"}
	case len(roles) == 0:
		return Identity{}, &TokenError{ReasonUnknownRole, "no " + ClientID + " roles"}
	}
	return Identity{Subject: c.Subject, Username: c.PreferredUsername, Roles: roles, ExpiresAt: c.ExpiresAt.Time}, nil
}

// tokenError describes a parser error in fixed words, because the error itself may
// quote the token. A token that is also wrong in another way isn't just expired.
func tokenError(err error) *TokenError {
	for _, e := range []struct {
		err    error
		detail string
	}{
		{errUnknownKey, "unknown signing key"},
		{jwt.ErrTokenMalformed, "not a JWT"},
		{jwt.ErrTokenSignatureInvalid, "bad signature or algorithm"},
		{jwt.ErrTokenUnverifiable, "cannot be verified with its key"},
		{jwt.ErrTokenInvalidIssuer, "iss is not MQTT_BROKER_JWT_ISSUER"},
		{jwt.ErrTokenRequiredClaimMissing, "no exp or iss"},
		{jwt.ErrTokenNotValidYet, "nbf is in the future"},
	} {
		if errors.Is(err, e.err) {
			return &TokenError{ReasonInvalid, e.detail}
		}
	}
	if errors.Is(err, jwt.ErrTokenExpired) {
		return &TokenError{ReasonExpired, "exp has passed"}
	}
	return &TokenError{ReasonInvalid, "invalid claims"}
}
