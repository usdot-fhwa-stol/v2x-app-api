export type ChartKind = 'stat' | 'timeseries' | 'bars' | 'stack';

export type PlotSeries = { name: string; values: number[]; total?: number };

export type Tick = { value: number; x: number; y: number };
export type XLabel = { text: string; x: number; anchor: 'start' | 'middle' | 'end' };
export type DrawnPath = { series: number; line: string; fill: string };
export type DrawnBar = { series: number; x: number; y: number; width: number; height: number };

export type DrawnChart = {
	width: number;
	height: number;
	yMax: number;
	ticks: Tick[];
	xLabels: XLabel[];
	paths: DrawnPath[];
	bars: DrawnBar[];
};

const BAR_METRICS = new Set([
	'mqtt_broker_j2735_publishes_rejected_total',
	'mqtt_broker_acl_denied_total',
	'mqtt_broker_regional_publishes_rejected_total'
]);

const STACK_METRICS = new Set([
	'mqtt_broker_listener_bytes_received_total',
	'mqtt_broker_listener_bytes_sent_total',
	'mqtt_broker_listener_publishes_received_total',
	'mqtt_broker_listener_publishes_sent_total'
]);

const WIDTH = 640;
const TIME_HEIGHT = 168;
const STAT_HEIGHT = 56;

type Pad = { l: number; r: number; t: number; b: number };
export const TIME_PAD: Pad = { l: 52, r: 8, t: 8, b: 22 };
const STAT_PAD: Pad = { l: 0, r: 0, t: 4, b: 2 };

type Frame = {
	width: number;
	height: number;
	pad: Pad;
	innerW: number;
	innerH: number;
	yMax: number;
	count: number;
};

/** One plot per metric name. Status cards pass `stat` themselves. */
export function plotKind(name: string): Exclude<ChartKind, 'stat'> {
	if (BAR_METRICS.has(name)) return 'bars';
	if (STACK_METRICS.has(name)) return 'stack';
	return 'timeseries';
}

export function seriesStats(values: number[]): { last: number; mean: number; max: number } | null {
	let count = 0;
	let sum = 0;
	let max = 0;
	let last = 0;
	let seen = false;
	for (const value of values) {
		if (!Number.isFinite(value)) continue;
		count += 1;
		sum += value;
		last = value;
		if (!seen || value > max) max = value;
		seen = true;
	}
	if (!seen) return null;
	return { last, mean: sum / count, max };
}

export function drawChart(kind: ChartKind, series: PlotSeries[], pollMs: number): DrawnChart | null {
	const values = series.map((item) => item.values.map(finiteOrZero));
	if (kind === 'stat') return drawStat(values);
	if (kind === 'bars') return drawBars(values, pollMs);
	if (kind === 'stack') return drawStack(values, pollMs);
	return drawLines(values, pollMs);
}

function finiteOrZero(value: number): number {
	return Number.isFinite(value) ? value : 0;
}

function niceMax(values: number[]): number {
	let max = 0;
	for (const value of values) {
		if (value > max) max = value;
	}
	if (max <= 0) return 1;
	const padded = max * 1.18;
	const exp = 10 ** Math.floor(Math.log10(padded));
	const fraction = padded / exp;
	const steps = [1, 2, 2.5, 5, 10];
	let nice = 10;
	for (const step of steps) {
		if (fraction <= step) {
			nice = step;
			break;
		}
	}
	return nice * exp;
}

function makeFrame(rows: number[][], height: number, pad: Pad, samples: number[]): Frame | null {
	const count = longest(rows);
	if (count === 0) return null;
	return {
		width: WIDTH,
		height,
		pad,
		innerW: WIDTH - pad.l - pad.r,
		innerH: height - pad.t - pad.b,
		yMax: niceMax(samples),
		count
	};
}

function alignRows(rows: number[][], count: number): number[][] {
	return rows.map((row) => {
		if (row.length === count) return row;
		if (row.length > count) return row.slice(row.length - count);
		return Array<number>(count - row.length).fill(0).concat(row);
	});
}

function yAt(box: Frame, value: number): number {
	return box.pad.t + box.innerH - (value / box.yMax) * box.innerH;
}

function xAt(box: Frame, index: number, seriesLength: number): number {
	const pos = box.count - seriesLength + index;
	if (box.count <= 1) return box.pad.l + box.innerW;
	return box.pad.l + (pos / (box.count - 1)) * box.innerW;
}

function coord(value: number): string {
	return value.toFixed(2);
}

function stepLine(row: number[], x: (index: number) => number, y: (value: number) => number): string {
	let path = `M ${coord(x(0))} ${coord(y(row[0]))}`;
	for (let i = 1; i < row.length; i++) {
		path += ` H ${coord(x(i))} V ${coord(y(row[i]))}`;
	}
	return path;
}

function closeToBaseline(line: string, x0: number, x1: number, baseline: number): string {
	return `${line} L ${coord(x1)} ${coord(baseline)} L ${coord(x0)} ${coord(baseline)} Z`;
}

function stepPoints(row: number[], x: (index: number) => number, y: (value: number) => number): Array<[number, number]> {
	const points: Array<[number, number]> = [[x(0), y(row[0])]];
	for (let i = 1; i < row.length; i++) {
		points.push([x(i), y(row[i - 1])]);
		points.push([x(i), y(row[i])]);
	}
	return points;
}

function bandPath(
	lower: number[],
	upper: number[],
	x: (index: number) => number,
	y: (value: number) => number
): string {
	const top = stepPoints(upper, x, y);
	const bottom = stepPoints(lower, x, y);
	let path = `M ${coord(top[0][0])} ${coord(top[0][1])}`;
	for (let i = 1; i < top.length; i++) path += ` L ${coord(top[i][0])} ${coord(top[i][1])}`;
	for (let i = bottom.length - 1; i >= 0; i--) path += ` L ${coord(bottom[i][0])} ${coord(bottom[i][1])}`;
	return `${path} Z`;
}

function formatAgo(ms: number): string {
	const seconds = Math.round(ms / 1000);
	if (seconds < 90) return `${seconds}s`;
	return `${Math.round(seconds / 60)}m`;
}

function anchorFor(fraction: number): XLabel['anchor'] {
	if (fraction === 0) return 'start';
	if (fraction === 1) return 'end';
	return 'middle';
}

function axisLabels(box: Frame, pollMs: number): XLabel[] {
	const right = box.pad.l + box.innerW;
	if (box.count < 2) return [{ text: 'now', x: right, anchor: 'end' }];
	const span = (box.count - 1) * pollMs;
	const fractions = [0, 1 / 3, 2 / 3, 1];
	return fractions.map((fraction) => ({
		text: fraction === 1 ? 'now' : formatAgo((1 - fraction) * span),
		x: box.pad.l + fraction * box.innerW,
		anchor: anchorFor(fraction)
	}));
}

function tickMarks(box: Frame): Tick[] {
	const fractions = [0, 0.5, 1];
	return fractions.map((fraction) => ({
		value: box.yMax * fraction,
		x: box.pad.l - 6,
		y: yAt(box, box.yMax * fraction)
	}));
}

function linePaths(box: Frame, rows: number[][]): DrawnPath[] {
	const baseline = yAt(box, 0);
	const paths: DrawnPath[] = [];
	rows.forEach((row, series) => {
		if (row.length < 2) return;
		const x = (index: number) => xAt(box, index, row.length);
		const y = (value: number) => yAt(box, value);
		const line = stepLine(row, x, y);
		paths.push({ series, line, fill: closeToBaseline(line, x(0), x(row.length - 1), baseline) });
	});
	return paths;
}

function drawLines(rows: number[][], pollMs: number): DrawnChart | null {
	const flat: number[] = [];
	for (const row of rows) for (const value of row) flat.push(value);
	const box = makeFrame(rows, TIME_HEIGHT, TIME_PAD, flat);
	if (!box || box.count < 2) return null;
	const paths = linePaths(box, rows);
	if (paths.length === 0) return null;
	return chartOf(box, pollMs, paths, []);
}

function drawStat(rows: number[][]): DrawnChart | null {
	const row = rows[0] ?? [];
	if (row.length < 2) return null;
	const box = makeFrame([row], STAT_HEIGHT, STAT_PAD, row);
	if (!box) return null;
	const paths = linePaths(box, [row]);
	return {
		width: WIDTH,
		height: STAT_HEIGHT,
		yMax: box.yMax,
		ticks: [],
		xLabels: [],
		paths,
		bars: []
	};
}

function stackTotals(rows: number[][]): number[] {
	if (rows.length === 0 || rows[0].length === 0) return [];
	return rows[0].map((_, index) => {
		let sum = 0;
		for (const row of rows) sum += row[index];
		return sum;
	});
}

function stackedFrame(rows: number[][], minCount: number): { aligned: number[][]; box: Frame } | null {
	const count = longest(rows);
	if (count < minCount) return null;
	const aligned = alignRows(rows, count);
	const box = makeFrame(aligned, TIME_HEIGHT, TIME_PAD, stackTotals(aligned));
	if (!box) return null;
	return { aligned, box };
}

function drawBars(rows: number[][], pollMs: number): DrawnChart | null {
	const framed = stackedFrame(rows, 1);
	if (!framed) return null;
	const { aligned, box } = framed;
	const slot = box.innerW / box.count;
	const gap = Math.min(1.5, slot * 0.2);
	const width = Math.max(slot - gap, 0.4);
	const bars: DrawnBar[] = [];
	aligned.forEach((row, series) => {
		row.forEach((value, index) => {
			if (value <= 0) return;
			const lower = sumBelow(aligned, series, index);
			const y = yAt(box, lower + value);
			bars.push({
				series,
				x: box.pad.l + index * slot + (slot - width) / 2,
				y,
				width,
				height: Math.max(yAt(box, lower) - y, 0)
			});
		});
	});
	return chartOf(box, pollMs, [], bars);
}

function drawStack(rows: number[][], pollMs: number): DrawnChart | null {
	const framed = stackedFrame(rows, 2);
	if (!framed) return null;
	const { aligned, box } = framed;
	const count = box.count;
	const x = (index: number) => xAt(box, index, count);
	const y = (value: number) => yAt(box, value);
	const running = Array<number>(count).fill(0);
	const paths: DrawnPath[] = [];
	aligned.forEach((row, series) => {
		const lower = running.slice();
		for (let i = 0; i < count; i++) running[i] += row[i];
		paths.push({ series, line: '', fill: bandPath(lower, running, x, y) });
	});
	return chartOf(box, pollMs, paths, []);
}

function longest(rows: number[][]): number {
	let count = 0;
	for (const row of rows) {
		if (row.length > count) count = row.length;
	}
	return count;
}

function sumBelow(rows: number[][], series: number, index: number): number {
	let sum = 0;
	for (let i = 0; i < series; i++) sum += rows[i][index];
	return sum;
}

function chartOf(box: Frame, pollMs: number, paths: DrawnPath[], bars: DrawnBar[]): DrawnChart {
	return {
		width: box.width,
		height: box.height,
		yMax: box.yMax,
		ticks: tickMarks(box),
		xLabels: axisLabels(box, pollMs),
		paths,
		bars
	};
}
