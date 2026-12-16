<script lang="ts">
	let { points, label }: { points: number[]; label: string } = $props();

	const poly = $derived.by(() => {
		if (points.length < 2) return '';
		const min = Math.min(...points);
		const max = Math.max(...points);
		const span = max - min || 1;
		return points
			.map((value, index) => {
				const x = (index / (points.length - 1)) * 100;
				const y = 28 - ((value - min) / span) * 24;
				return `${x.toFixed(2)},${y.toFixed(2)}`;
			})
			.join(' ');
	});
</script>

<svg viewBox="0 0 100 32" class="h-8 w-full text-sky-700" role="img" aria-label={label}>
	{#if poly}
		<polyline fill="none" stroke="currentColor" stroke-width="1.5" points={poly} />
	{:else}
		<text x="0" y="20" class="fill-gray-400 text-[10px]">waiting</text>
	{/if}
</svg>
