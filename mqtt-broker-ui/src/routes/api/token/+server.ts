import { json } from '@sveltejs/kit';
import type { RequestHandler } from './$types';
import { fetchUpstreamToken } from '$lib/server/brokerProxy';

export const POST: RequestHandler = async () => {
	const data = await fetchUpstreamToken();
	return json(data);
};
