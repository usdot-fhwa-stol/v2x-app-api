<script lang="ts">
	import { onMount } from 'svelte';
	import MetricChart from './MetricChart.svelte';
	import {
		BROKER_POLL_MS,
		METRIC_HELP,
		brokerBrowserUrl,
		counterRates,
		formatCount,
		labelKey,
		metricOrder,
		pushHistory,
		seriesKey,
		summarizeRejections,
		type BrokerFetch,
		type BrokerMetrics,
		type CounterPoll,
		type RejectionSummary
	} from '$lib/brokerApi';
	import { plotKind, type ChartKind, type PlotSeries } from '$lib/metricPlot';

	let { fetchJson }: { fetchJson: BrokerFetch } = $props();

	type Row = { labels: string; value: number; history: number[] };

	function nextHistory(existing: number[] | undefined, nextPoint: number | null, reset: boolean): number[] {
		if (nextPoint == null) return reset ? [] : (existing ?? []);
		return pushHistory(existing ?? [], nextPoint, false);
	}

	let groups = $state<{ name: string; help: string; kind: ChartKind; series: PlotSeries[] }[]>([]);
	let rejections = $state<RejectionSummary>(summarizeRejections([]));
	let messageText = $state('');
	let previous: CounterPoll | null = null;
	let inFlight = false;

	async function load() {
		if (inFlight) return;
		inFlight = true;
		const at = Date.now();
		try {
			const body = await fetchJson<BrokerMetrics>(brokerBrowserUrl(['metrics']));
			const samples = body.samples ?? [];
			if (samples.length === 0) throw new Error('The broker returned no metrics.');
			rejections = summarizeRejections(samples);
			const { poll, rates, restarted } = counterRates(previous, samples, at);
			previous = poll;
			const byName: Record<string, Row[]> = {};
			for (const sample of samples) {
				const labels = labelKey(sample.labels);
				const rows = byName[sample.name] ?? [];
				const seriesName = labels || 'total';
				const existing = groups
					.find((group) => group.name === sample.name)
					?.series.find((item) => item.name === seriesName);
				const isCounter = sample.name.endsWith('_total');
				const nextPoint = isCounter ? rates[seriesKey(sample)] : sample.value;
				const history = nextHistory(existing?.values, nextPoint, restarted);
				rows.push({ labels, value: sample.value, history });
				byName[sample.name] = rows;
			}
			groups = Object.entries(byName)
				.sort((a, b) => metricOrder(a[0]) - metricOrder(b[0]) || a[0].localeCompare(b[0]))
				.map(([name, rows]) => ({
					name,
					help: METRIC_HELP[name] ?? '',
					kind: plotKind(name),
					series: rows.map((row) => ({
						name: row.labels || 'total',
						values: row.history,
						total: row.value
					}))
				}));
			messageText = '';
		} catch (e) {
			messageText = e instanceof Error ? e.message : 'Metrics request failed';
		} finally {
			inFlight = false;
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
	<p class="text-sm text-gray-600">
		Live <code>mqtt_broker_</code> samples from the admin metrics endpoint. Rates are for this browser tab.
		Each chart starts at zero. A broker restart starts the series over.
	</p>
	{#if messageText}
		<p class="text-sm" role="status">{messageText}</p>
	{/if}

	<div class="space-y-2">
		<div class="flex items-baseline justify-between gap-2">
			<h2 class="text-sm font-semibold text-gray-800">Client rejections</h2>
			<span class="text-xs text-gray-500">Total since broker start: {formatCount(rejections.total)}</span>
		</div>
		<div class="grid gap-3 sm:grid-cols-2 lg:grid-cols-4">
			<article
				class="rounded border p-3 {rejections.j2735.total > 0
					? 'border-red-300 bg-red-50'
					: 'border-gray-200 bg-white'}"
			>
				<h3 class="text-xs font-medium text-gray-600">J2735 rejected</h3>
				<p class="mt-1 text-xl font-semibold {rejections.j2735.total > 0 ? 'text-red-800' : 'text-gray-900'}">
					{formatCount(rejections.j2735.total)}
				</p>
				{#if rejections.j2735.breakdown.length}
					<ul class="mt-2 space-y-0.5 text-xs text-gray-700">
						{#each rejections.j2735.breakdown as item (item.label)}
							<li class="flex justify-between gap-2">
								<span>{item.label}</span>
								<span class="font-medium">{formatCount(item.value)}</span>
							</li>
						{/each}
					</ul>
				{:else}
					<p class="mt-1 text-xs text-gray-500">Stale or invalid frames</p>
				{/if}
			</article>

			<article
				class="rounded border p-3 {rejections.auth.total > 0
					? 'border-amber-300 bg-amber-50'
					: 'border-gray-200 bg-white'}"
			>
				<h3 class="text-xs font-medium text-gray-600">Auth rejected</h3>
				<p class="mt-1 text-xl font-semibold {rejections.auth.total > 0 ? 'text-amber-900' : 'text-gray-900'}">
					{formatCount(rejections.auth.total)}
				</p>
				{#if rejections.auth.breakdown.length}
					<ul class="mt-2 space-y-0.5 text-xs text-gray-700">
						{#each rejections.auth.breakdown as item (item.label)}
							<li class="flex justify-between gap-2">
								<span>{item.label}</span>
								<span class="font-medium">{formatCount(item.value)}</span>
							</li>
						{/each}
					</ul>
				{:else}
					<p class="mt-1 text-xs text-gray-500">Failed login attempts</p>
				{/if}
			</article>

			<article
				class="rounded border p-3 {rejections.acl.total > 0
					? 'border-amber-300 bg-amber-50'
					: 'border-gray-200 bg-white'}"
			>
				<h3 class="text-xs font-medium text-gray-600">ACL denied</h3>
				<p class="mt-1 text-xl font-semibold {rejections.acl.total > 0 ? 'text-amber-900' : 'text-gray-900'}">
					{formatCount(rejections.acl.total)}
				</p>
				{#if rejections.acl.breakdown.length}
					<ul class="mt-2 space-y-0.5 text-xs text-gray-700">
						{#each rejections.acl.breakdown as item (item.label)}
							<li class="flex justify-between gap-2">
								<span>{item.label}</span>
								<span class="font-medium">{formatCount(item.value)}</span>
							</li>
						{/each}
					</ul>
				{:else}
					<p class="mt-1 text-xs text-gray-500">Publish, subscribe, or delivery</p>
				{/if}
			</article>

			<article
				class="rounded border p-3 {rejections.regional.total > 0
					? 'border-amber-300 bg-amber-50'
					: 'border-gray-200 bg-white'}"
			>
				<h3 class="text-xs font-medium text-gray-600">Regional rejected</h3>
				<p class="mt-1 text-xl font-semibold {rejections.regional.total > 0 ? 'text-amber-900' : 'text-gray-900'}">
					{formatCount(rejections.regional.total)}
				</p>
				<p class="mt-1 text-xs text-gray-500">Invalid geohash topic levels</p>
			</article>
		</div>
	</div>

	<div class="grid gap-3 lg:grid-cols-2">
		{#each groups as group (group.name)}
			<article class="rounded border border-gray-200 bg-white p-3">
				<h3 class="font-medium">{group.name.replace(/^mqtt_broker_/, '')}</h3>
				{#if group.help}
					<p class="text-xs text-gray-500">{group.help}</p>
				{/if}
				<MetricChart
					kind={group.kind}
					series={group.series}
					label={group.name}
					rate={group.name.endsWith('_total')}
				/>
			</article>
		{/each}
	</div>
</section>
