import { env } from '$env/dynamic/private';
import { error } from '@sveltejs/kit';
import { validateApiBaseUrl } from '$lib/auth';

export type BrokerUiConfig = {
	apiBaseUrl: string;
	username: string;
	password: string;
};

/**
 * Read upstream v2x-app-api settings from private server environment variables.
 * Required: V2X_API_USERNAME, V2X_API_PASSWORD
 * Optional: V2X_API_BASE_URL (defaults to http://v2x-app-api:8080)
 */
export function getBrokerUiConfig(): BrokerUiConfig {
	const username = env.V2X_API_USERNAME?.trim() ?? '';
	const password = env.V2X_API_PASSWORD?.trim() ?? '';

	if (!username || !password) {
		throw error(
			500,
			'Broker admin UI credentials are not configured. Set V2X_API_USERNAME and V2X_API_PASSWORD.'
		);
	}

	let apiBaseUrl: string;
	try {
		apiBaseUrl = validateApiBaseUrl(env.V2X_API_BASE_URL);
	} catch (e) {
		throw error(
			500,
			e instanceof Error
				? `V2X_API_BASE_URL is invalid: ${e.message}`
				: 'V2X_API_BASE_URL is invalid'
		);
	}

	return { apiBaseUrl, username, password };
}
