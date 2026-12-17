<script lang="ts">
	import { BROKER_POLL_MS, formatCount } from '$lib/brokerApi';
	import { TIME_PAD, drawChart, seriesStats, type ChartKind, type PlotSeries } from '$lib/metricPlot';

	let {
		kind,
		series,
		label,
		rate = false
	}: { kind: ChartKind; series: PlotSeries[]; label: string; rate?: boolean } = $props();

	const SERIES_COLORS = ['#0369a1', '#0f766e', '#b45309', '#be123c', '#6d28d9', '#3f6212'];

	const drawn = $derived(drawChart(kind, series, BROKER_POLL_MS));
	const stats = $derived(series.map((item) => seriesStats(item.values)));

	function color(index: number): string {
		return SERIES_COLORS[index % SERIES_COLORS.length];
	}
</script>

{#if drawn}
	<svg
		viewBox="0 0 {drawn.width} {drawn.height}"
		class="w-full {kind === 'stat' ? 'h-14' : 'h-40'}"
		role="img"
	>
		<title>{label}</title>
		{#each drawn.ticks as tick (`${tick.value}`)}
			<line
				x1={drawn.width - TIME_PAD.r}
				x2={TIME_PAD.l}
				y1={tick.y}
				y2={tick.y}
				stroke="#e5e7eb"
				stroke-width="1"
			/>
			<text x={tick.x} y={tick.y + 4} text-anchor="end" fill="#6b7280" font-size="14">
				{formatCount(tick.value)}
			</text>
		{/each}
		{#each drawn.paths as path (`path-${path.series}`)}
			<path d={path.fill} fill={color(path.series)} opacity={kind === 'stack' ? '0.8' : '0.18'} />
			{#if path.line}
				<path d={path.line} fill="none" stroke={color(path.series)} stroke-width="2" />
			{/if}
		{/each}
		{#each drawn.bars as bar (`bar-${bar.series}-${bar.x}`)}
			<rect x={bar.x} y={bar.y} width={bar.width} height={bar.height} fill={color(bar.series)} />
		{/each}
		{#each drawn.xLabels as mark (`x-${mark.text}-${mark.x}`)}
			<text x={mark.x} y={drawn.height - 4} text-anchor={mark.anchor} fill="#6b7280" font-size="14">
				{mark.text}
			</text>
		{/each}
	</svg>
{:else}
	<p class="text-xs text-gray-400">waiting</p>
{/if}

{#if kind !== 'stat' && series.length > 0}
	<table class="mt-2 w-full text-xs">
		<thead>
			<tr class="text-right text-gray-500">
				<th class="pb-1 text-left font-medium">Series</th>
				<th class="pb-1 font-medium">Total</th>
				<th class="pb-1 font-medium">Last{rate ? ' /s' : ''}</th>
				<th class="pb-1 font-medium">Mean{rate ? ' /s' : ''}</th>
				<th class="pb-1 font-medium">Max{rate ? ' /s' : ''}</th>
			</tr>
		</thead>
		<tbody>
			{#each series as item, index (item.name)}
				{@const row = stats[index]}
				<tr class="border-t border-gray-100 text-right">
					<td class="py-1 text-left text-gray-700">
						<span class="mr-1 inline-block h-0.5 w-3 align-middle" style="background:{color(index)}"></span>
						{item.name || 'total'}
					</td>
					<td class="font-medium">{formatCount(item.total ?? row?.last ?? Number.NaN)}</td>
					<td>{row ? formatCount(row.last) : '—'}</td>
					<td>{row ? formatCount(row.mean) : '—'}</td>
					<td>{row ? formatCount(row.max) : '—'}</td>
				</tr>
			{/each}
		</tbody>
	</table>
{/if}
