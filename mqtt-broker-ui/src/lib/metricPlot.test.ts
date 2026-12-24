import { describe, expect, it } from 'vitest';
import { drawChart, plotKind, seriesStats } from './metricPlot';

describe('plotKind', () => {
	it('picks bars, stack, or a time series from the metric name', () => {
		expect(plotKind('mqtt_broker_j2735_publishes_rejected_total')).toBe('bars');
		expect(plotKind('mqtt_broker_acl_denied_total')).toBe('bars');
		expect(plotKind('mqtt_broker_regional_publishes_rejected_total')).toBe('bars');
		expect(plotKind('mqtt_broker_listener_bytes_sent_total')).toBe('stack');
		expect(plotKind('mqtt_broker_listener_publishes_received_total')).toBe('stack');
		expect(plotKind('mqtt_broker_auth_attempts_total')).toBe('timeseries');
		expect(plotKind('mqtt_broker_clients_connected')).toBe('timeseries');
	});
});

describe('seriesStats', () => {
	it('returns last, mean, and max', () => {
		expect(seriesStats([1, 3, 2])).toEqual({ last: 2, mean: 2, max: 3 });
		expect(seriesStats([])).toBeNull();
	});
});

describe('drawChart', () => {
	it('holds a time series flat when the rate barely moves', () => {
		const drawn = drawChart('timeseries', [{ name: 'rate', values: [5, 6] }], 5_000);
		expect(drawn).not.toBeNull();
		const nums = drawn?.paths[0].line.match(/[\d.]+/g)?.map(Number) ?? [];
		const delta = Math.abs(nums[1] - nums[3]);
		expect(delta).toBeGreaterThan(0);
		expect(delta).toBeLessThan(30);
		expect(drawn?.paths[0].line).toMatch(/^M [\d.]+ [\d.]+ H [\d.]+ V [\d.]+$/);
		expect(drawn?.xLabels.at(-1)?.text).toBe('now');
	});

	it('draws one bar per positive sample and stacks the next series above it', () => {
		const drawn = drawChart(
			'bars',
			[
				{ name: 'stale', values: [0, 2] },
				{ name: 'invalid', values: [0, 1] }
			],
			5_000
		);
		expect(drawn?.bars).toHaveLength(2);
		const lower = drawn?.bars.find((bar) => bar.series === 0);
		const upper = drawn?.bars.find((bar) => bar.series === 1);
		if (!lower || !upper) throw new Error('missing bar');
		expect(upper.y).toBeLessThan(lower.y);
		expect(upper.x).toBeCloseTo(lower.x);
	});

	it('stacks listener series into closed bands', () => {
		const drawn = drawChart(
			'stack',
			[
				{ name: 'tls', values: [10, 10] },
				{ name: 'tcp', values: [4, 4] }
			],
			5_000
		);
		expect(drawn?.paths).toHaveLength(2);
		expect(drawn?.paths.every((path) => path.fill.endsWith('Z'))).toBe(true);
		expect(drawn?.yMax).toBeGreaterThanOrEqual(14);
	});

	it('draws a stat area from zero and skips a single sample', () => {
		expect(drawChart('stat', [{ name: 'clients', values: [5] }], 5_000)).toBeNull();
		const drawn = drawChart('stat', [{ name: 'clients', values: [5, 5] }], 5_000);
		expect(drawn?.ticks).toEqual([]);
		expect(drawn?.paths[0].fill.endsWith('Z')).toBe(true);
	});
});
