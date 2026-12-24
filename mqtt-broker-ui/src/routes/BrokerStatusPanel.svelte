<script lang="ts">
	import { onMount } from 'svelte';
	import MetricChart from './MetricChart.svelte';
	import {
		BROKER_POLL_MS,
		brokerBrowserUrl,
		counterRate,
		formatCount,
		formatInstant,
		formatUptime,
		pushHistory,
		type BrokerFetch,
		type BrokerReloadResult,
		type BrokerStatus
	} from '$lib/brokerApi';

	let { fetchJson }: { fetchJson: BrokerFetch } = $props();

	let status = $state<BrokerStatus | null>(null);
	let messageText = $state('');
	let loadError = $state('');
	let busy = $state(false);
	let rates = $state<Record<string, number[]>>({});
	let gauges = $state<Record<string, number[]>>({});

	const rateKeys = [
		'messagesReceived',
		'messagesSent',
		'messagesDropped',
		'bytesReceived',
		'bytesSent'
	] as const;
	const gaugeKeys = ['clientsConnected', 'subscriptions', 'retainedMessages', 'inflightMessages'] as const;

	let previous: BrokerStatus | null = null;
	let previousAt = 0;
	let inFlight = false;

	const rateLabels: Record<(typeof rateKeys)[number], string> = {
		messagesReceived: 'Messages received /s',
		messagesSent: 'Messages sent /s',
		messagesDropped: 'Messages dropped /s',
		bytesReceived: 'Bytes received /s',
		bytesSent: 'Bytes sent /s'
	};

	const gaugeLabels: Record<(typeof gaugeKeys)[number], string> = {
		clientsConnected: 'Clients connected',
		subscriptions: 'Subscriptions',
		retainedMessages: 'Retained messages',
		inflightMessages: 'In flight'
	};

	async function load() {
		if (inFlight) return;
		inFlight = true;
		const at = Date.now();
		try {
			const next = await fetchJson<BrokerStatus>(brokerBrowserUrl(['status']));
			const reset = previous != null && next.uptimeSeconds < previous.uptimeSeconds;
			let nextRates = rates;
			for (const key of rateKeys) {
				const rate = counterRate(
					reset ? undefined : previous?.[key],
					reset ? undefined : previousAt,
					next[key],
					at
				);
				if (rate == null) {
					if (reset) nextRates = { ...nextRates, [key]: [] };
				} else {
					nextRates = { ...nextRates, [key]: pushHistory(nextRates[key] ?? [], rate, false) };
				}
			}
			let nextGauges = gauges;
			for (const key of gaugeKeys) {
				nextGauges = { ...nextGauges, [key]: pushHistory(nextGauges[key] ?? [], next[key], reset) };
			}
			rates = nextRates;
			gauges = nextGauges;
			previous = next;
			previousAt = at;
			status = next;
			loadError = '';
		} catch (e) {
			loadError = e instanceof Error ? e.message : 'Status request failed';
		} finally {
			inFlight = false;
		}
	}

	async function reload() {
		busy = true;
		try {
			const result = await fetchJson<BrokerReloadResult>(brokerBrowserUrl(['reload']), { method: 'POST' });
			messageText = `Reload requested. Config version ${result.configVersion}.`;
			await load();
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Reload failed';
		} finally {
			busy = false;
		}
	}

	onMount(() => {
		void load();
		const id = setInterval(() => {
			void load();
		}, BROKER_POLL_MS);
		return () => clearInterval(id);
	});
</script>

<section class="space-y-4">
	<div class="flex flex-wrap items-center justify-between gap-3">
		<p class="text-sm text-gray-600">
			Saves reach the broker within a second. Reload forces a read now.
		</p>
		<button
			type="button"
			class="rounded bg-gray-800 px-3 py-2 text-sm text-white disabled:opacity-50"
			onclick={reload}
			disabled={busy}
		>
			{busy ? 'Reloading…' : 'Reload configuration'}
		</button>
	</div>

	{#if messageText}
		<p class="text-sm text-gray-800" role="status">{messageText}</p>
	{/if}
	{#if loadError}
		<p class="text-sm text-gray-800" role="status">{loadError}</p>
	{/if}

	{#if status}
		<dl class="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
			<div class="rounded border border-gray-200 bg-white p-3">
				<dt class="text-xs text-gray-500">Version</dt>
				<dd class="font-medium">{status.version}</dd>
			</div>
			<div class="rounded border border-gray-200 bg-white p-3">
				<dt class="text-xs text-gray-500">Uptime</dt>
				<dd class="font-medium">{formatUptime(status.uptimeSeconds)}</dd>
			</div>
			<div class="rounded border border-gray-200 bg-white p-3">
				<dt class="text-xs text-gray-500">Config version</dt>
				<dd class="font-medium">{status.configVersion}</dd>
				<dd class="text-xs text-gray-500">{formatInstant(status.configLoadedAt)}</dd>
			</div>
			<div class="rounded border border-gray-200 bg-white p-3">
				<dt class="text-xs text-gray-500">Listeners</dt>
				<dd class="font-medium">{status.listeners?.length ? status.listeners.join(', ') : '—'}</dd>
			</div>
			<div class="rounded border border-gray-200 bg-white p-3">
				<dt class="text-xs text-gray-500">Clients</dt>
				<dd class="font-medium">{status.clientsConnected} connected</dd>
				<dd class="text-xs text-gray-500">
					{status.clientsDisconnected} disconnected sessions, max {status.clientsMaximum}
				</dd>
			</div>
			<div class="rounded border border-gray-200 bg-white p-3">
				<dt class="text-xs text-gray-500">Retained with publish or broker expiry</dt>
				<dd class="font-medium">{status.retainedMessagesWithExpiry}</dd>
			</div>
			<div class="rounded border border-gray-200 bg-white p-3">
				<dt class="text-xs text-gray-500">Started</dt>
				<dd class="font-medium">{formatInstant(status.startedAt)}</dd>
			</div>
		</dl>

		<div class="grid gap-3 sm:grid-cols-2 lg:grid-cols-3">
			{#each gaugeKeys as key (key)}
				<div class="rounded border border-gray-200 bg-white p-3">
					<p class="text-xs text-gray-500">{gaugeLabels[key]}</p>
					<p class="text-xl font-semibold">{status[key]}</p>
					<MetricChart kind="stat" series={[{ name: gaugeLabels[key], values: gauges[key] ?? [] }]} label={gaugeLabels[key]} />
				</div>
			{/each}
			{#each rateKeys as key (key)}
				<div class="rounded border border-gray-200 bg-white p-3">
					<p class="text-xs text-gray-500">{rateLabels[key]}</p>
					<p class="text-xl font-semibold">
						{rates[key]?.length ? formatCount(rates[key][rates[key].length - 1]) : '—'}
					</p>
					<MetricChart kind="stat" series={[{ name: rateLabels[key], values: rates[key] ?? [] }]} label={rateLabels[key]} />
				</div>
			{/each}
		</div>
	{:else if !loadError}
		<p class="text-sm text-gray-600">Loading status…</p>
	{/if}
</section>
