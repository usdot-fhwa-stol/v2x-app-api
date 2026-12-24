<script lang="ts">
	import { onMount } from 'svelte';
	import {
		BROKER_POLL_MS,
		brokerBrowserUrl,
		counterRate,
		formatCount,
		formatInstant,
		type BrokerClient,
		type BrokerClientList,
		type BrokerFetch,
		type BrokerRejectionList
	} from '$lib/brokerApi';

	let { fetchJson, onDeny }: { fetchJson: BrokerFetch; onDeny: (client: BrokerClient) => void } = $props();

	let username = $state('');
	let limit = $state(100);
	let list = $state<BrokerClientList | null>(null);
	let rejections = $state<BrokerRejectionList | null>(null);
	let selected = $state<BrokerClient | null>(null);
	let messageText = $state('');
	let loadError = $state('');
	let busy = $state(false);

	type Rate = { publishesIn: number | null; publishesOut: number | null; bytesIn: number | null; bytesOut: number | null };
	let rates = $state<Record<string, Rate>>({});
	let previous: Record<string, { at: number; messagesReceived: number; messagesSent: number; bytesReceived: number; bytesSent: number }> = {};

	let loadSeq = 0;
	let inFlight = false;

	function remember(clients: BrokerClient[], at: number) {
		const next: Record<string, Rate> = {};
		for (const client of clients) {
			const prior = previous[client.clientId];
			next[client.clientId] = {
				publishesIn: counterRate(prior?.messagesReceived, prior?.at, client.messagesReceived ?? 0, at),
				publishesOut: counterRate(prior?.messagesSent, prior?.at, client.messagesSent ?? 0, at),
				bytesIn: counterRate(prior?.bytesReceived, prior?.at, client.bytesReceived ?? 0, at),
				bytesOut: counterRate(prior?.bytesSent, prior?.at, client.bytesSent ?? 0, at)
			};
			previous[client.clientId] = {
				at,
				messagesReceived: client.messagesReceived ?? 0,
				messagesSent: client.messagesSent ?? 0,
				bytesReceived: client.bytesReceived ?? 0,
				bytesSent: client.bytesSent ?? 0
			};
		}
		rates = next;
	}

	function rateText(value: number | null | undefined, unit: string): string {
		if (value == null) return '—';
		return `${formatCount(value)} ${unit}`;
	}

	function protocolLabel(version: number): string {
		if (version === 3) return 'MQTT 3.1';
		if (version === 4) return 'MQTT 3.1.1';
		if (version === 5) return 'MQTT 5';
		return String(version);
	}

	/** Only the latest request updates the panel, so a new filter replaces a pending poll. */
	async function load() {
		const seq = ++loadSeq;
		inFlight = true;
		const at = Date.now();
		try {
			const query = { username: username.trim(), limit };
			const [clientsResult, rejectionsResult] = await Promise.allSettled([
				fetchJson<BrokerClientList>(brokerBrowserUrl(['clients'], query)),
				fetchJson<BrokerRejectionList>(brokerBrowserUrl(['rejections'], query))
			]);
			if (seq !== loadSeq) return;
			if (clientsResult.status === 'rejected') throw clientsResult.reason;
			list = clientsResult.value;
			if (rejectionsResult.status === 'fulfilled') {
				rejections = rejectionsResult.value;
			}
			remember(list.clients, at);
			if (selected) {
				const selectedId = selected.clientId;
				const fresh = list.clients.find((client) => client.clientId === selectedId);
				if (fresh) {
					selected = {
						...selected,
						messagesReceived: fresh.messagesReceived,
						messagesSent: fresh.messagesSent,
						bytesReceived: fresh.bytesReceived,
						bytesSent: fresh.bytesSent,
						messagesDropped: fresh.messagesDropped
					};
				}
			}
			loadError = '';
		} catch (e) {
			loadError = e instanceof Error ? e.message : 'Client request failed';
		} finally {
			if (seq === loadSeq) inFlight = false;
		}
	}

	async function openClient(clientId: string) {
		try {
			selected = await fetchJson<BrokerClient>(brokerBrowserUrl(['client'], { clientId }));
			messageText = '';
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Client request failed';
		}
	}

	async function disconnect(clientId: string) {
		if (!confirm(`Disconnect ${clientId}? The session is discarded, but the client can reconnect at once with the same token. To keep it out, deny its subject.`)) return;
		busy = true;
		try {
			await fetchJson(brokerBrowserUrl(['client'], { clientId }), { method: 'DELETE' });
			if (selected?.clientId === clientId) selected = null;
			await load();
			messageText = `Disconnected ${clientId}.`;
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Disconnect failed';
		} finally {
			busy = false;
		}
	}

	onMount(() => {
		void load();
		const id = setInterval(() => {
			if (!inFlight) void load();
		}, BROKER_POLL_MS);
		return () => clearInterval(id);
	});
</script>

<section class="space-y-4">
	<form
		class="flex flex-wrap items-end gap-3"
		onsubmit={(event) => {
			event.preventDefault();
			messageText = '';
			void load();
		}}
	>
		<label class="text-sm">
			Username
			<input class="mt-1 block rounded border border-gray-300 px-2 py-1" bind:value={username} />
		</label>
		<label class="text-sm">
			Limit
			<input
				class="mt-1 block w-24 rounded border border-gray-300 px-2 py-1"
				type="number"
				min="1"
				max="10000"
				bind:value={limit}
			/>
		</label>
		<button type="submit" class="rounded bg-gray-800 px-3 py-2 text-sm text-white">Refresh</button>
	</form>

	{#if messageText}
		<p class="text-sm" role="status">{messageText}</p>
	{/if}
	{#if loadError}
		<p class="text-sm" role="status">{loadError}</p>
	{/if}

	<p class="text-sm text-gray-600">
		Disconnect only closes the connection: the client can reconnect at once with the same token. To keep a
		client out, deny its subject.
	</p>

	{#if list}
		<p class="text-xs text-gray-500">
			Showing {list.clients.length} of {list.total}{list.truncated ? ' (truncated)' : ''}.
		</p>
		<div class="overflow-x-auto rounded border border-gray-200 bg-white">
			<table class="min-w-full text-left text-sm">
				<thead class="bg-gray-50 text-xs text-gray-500">
					<tr>
						<th class="px-3 py-2">Client</th>
						<th class="px-3 py-2">User and subject</th>
						<th class="px-3 py-2">Auth and token expiry</th>
						<th class="px-3 py-2">State</th>
						<th class="px-3 py-2">Listener</th>
						<th class="px-3 py-2">Subs</th>
						<th class="px-3 py-2">Publish in</th>
						<th class="px-3 py-2">Publish out</th>
						<th class="px-3 py-2"></th>
					</tr>
				</thead>
				<tbody>
					{#each list.clients as client (client.clientId)}
						<tr class="border-t border-gray-100">
							<td class="px-3 py-2">
								<button type="button" class="text-sky-800 underline" onclick={() => openClient(client.clientId)}>
									{client.clientId}
								</button>
								<div class="text-xs text-gray-500">{client.remoteAddress ?? ''}</div>
							</td>
							<td class="px-3 py-2">
								{client.username ?? '—'}
								{#if client.subject}
									<div class="font-mono text-xs text-gray-500">{client.subject}</div>
								{/if}
							</td>
							<td class="px-3 py-2">
								{client.authMethod ?? '—'}
								{#if client.tokenExpiresAt}
									<div class="text-xs text-gray-500">{formatInstant(client.tokenExpiresAt)}</div>
								{/if}
							</td>
							<td class="px-3 py-2">
								{client.connected ? 'connected' : 'disconnected'}
								<div class="text-xs text-gray-500">{protocolLabel(client.protocolVersion)}</div>
							</td>
							<td class="px-3 py-2">{client.listener ?? '—'}</td>
							<td class="px-3 py-2">{client.subscriptionCount}</td>
							<td class="px-3 py-2">
								{rateText(rates[client.clientId]?.publishesIn, '/s')}
								<div class="text-xs text-gray-500">{rateText(rates[client.clientId]?.bytesIn, 'B/s')}</div>
							</td>
							<td class="px-3 py-2">
								{rateText(rates[client.clientId]?.publishesOut, '/s')}
								<div class="text-xs text-gray-500">{rateText(rates[client.clientId]?.bytesOut, 'B/s')}</div>
							</td>
							<td class="px-3 py-2">
								<button
									type="button"
									class="text-red-700 disabled:opacity-50"
									disabled={busy}
									onclick={() => disconnect(client.clientId)}
								>
									Disconnect
								</button>
								{#if client.subject}
									<button type="button" class="whitespace-nowrap text-red-700" onclick={() => onDeny(client)}>
										Deny subject
									</button>
								{/if}
							</td>
						</tr>
					{/each}
				</tbody>
			</table>
		</div>
	{/if}

	{#if selected}
		<div class="rounded border border-gray-200 bg-white p-3 text-sm">
			<h3 class="font-medium">{selected.clientId}</h3>
			<p class="text-gray-600">
				{selected.connected ? `Connected ${formatInstant(selected.connectedAt)}` : `Disconnected ${formatInstant(selected.disconnectedAt)}`}
				· clean session {selected.cleanSession ? 'yes' : 'no'} · inflight {selected.inflightMessages}
				· publishes {selected.messagesReceived ?? 0} in / {selected.messagesSent ?? 0} out
				· dropped {selected.messagesDropped ?? 0}
				· bytes {selected.bytesReceived ?? 0} in / {selected.bytesSent ?? 0} out
			</p>
			{#if selected.subscriptions?.length}
				<ul class="mt-2 space-y-1">
					{#each selected.subscriptions as sub (`${sub.filter}:${sub.qos}`)}
						<li><code>{sub.filter}</code> QoS {sub.qos}</li>
					{/each}
				</ul>
			{:else}
				<p class="mt-2 text-gray-500">No subscriptions in this response.</p>
			{/if}
		</div>
	{/if}

	{#if rejections}
		<div class="space-y-2">
			<div class="flex items-baseline justify-between gap-2">
				<h3 class="text-sm font-semibold text-gray-800">Recent rejected publishes</h3>
				<p class="text-xs text-gray-500">
					Showing {rejections.rejections.length} of {rejections.total}{rejections.truncated ? ' (truncated)' : ''}
				</p>
			</div>
			<p class="text-xs text-gray-600">
				J2735 publishes the broker refused. An MQTT 5 client stays connected after a rejection; an MQTT 3
				client is disconnected. The broker records at most one entry per client, topic and reason each
				minute, so these entries are not a count. The Metrics tab has the counts.
			</p>
			{#if rejections.rejections.length}
				<div class="overflow-x-auto rounded border border-gray-200 bg-white">
					<table class="min-w-full text-left text-sm">
						<thead class="bg-gray-50 text-xs text-gray-500">
							<tr>
								<th class="px-3 py-2">Time</th>
								<th class="px-3 py-2">Client</th>
								<th class="px-3 py-2">User</th>
								<th class="px-3 py-2">Type</th>
								<th class="px-3 py-2">Reason</th>
								<th class="px-3 py-2">Topic</th>
							</tr>
						</thead>
						<tbody>
							{#each rejections.rejections as item, idx (`${item.rejectedAt}:${item.clientId}:${idx}`)}
								<tr class="border-t border-gray-100">
									<td class="whitespace-nowrap px-3 py-2 text-xs text-gray-600">
										{formatInstant(item.rejectedAt)}
									</td>
									<td class="px-3 py-2">
										<div class="font-medium">{item.clientId}</div>
										<div class="text-xs text-gray-500">
											{item.remoteAddress ?? ''}{item.remoteAddress ? ' · ' : ''}{protocolLabel(item.protocolVersion)}
										</div>
									</td>
									<td class="px-3 py-2">{item.username ?? '—'}</td>
									<td class="px-3 py-2 font-mono text-xs">{item.messageType || '—'}</td>
									<td class="px-3 py-2">
										<span
											class="inline-block rounded px-2 py-0.5 text-xs font-medium {item.reason === 'stale'
												? 'bg-amber-100 text-amber-900'
												: 'bg-red-100 text-red-900'}"
										>
											{item.reason}
										</span>
										{#if item.error}
											<div class="mt-0.5 text-xs text-gray-500">{item.error}</div>
										{/if}
									</td>
									<td class="px-3 py-2 font-mono text-xs text-gray-700">{item.topic}</td>
								</tr>
							{/each}
						</tbody>
					</table>
				</div>
			{:else}
				<p class="text-xs text-gray-500">No recent J2735 rejections.</p>
			{/if}
		</div>
	{/if}
</section>
