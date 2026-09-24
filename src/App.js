import React, { useState, useEffect, useMemo, useRef } from 'react';
import axios from 'axios';
import {
  LineChart, Line, ComposedChart, BarChart, Bar, PieChart, Pie, Cell,
  XAxis, YAxis, CartesianGrid, Tooltip, Legend, ResponsiveContainer,
  LabelList
} from 'recharts';
import { LayoutDashboard, Archive, Bot, Send, User, DollarSign, Package, TableProperties, BarChart3, RefreshCw } from 'lucide-react';

const CHART_COLORS = ['#2563eb', '#7c3aed', '#db2777', '#e11d48', '#eab308', '#0891b2', '#475569'];

// Extended palette for RankedBarList: first 7 are identical to CHART_COLORS
// above (kept for visual continuity with the other charts still using that
// array), then programmatically generated additional hues so every row up
// to the max selectable count (20, per TOP_LIMIT_OPTIONS) gets its own
// distinct color -- CHART_COLORS alone would start repeating from the 8th
// row via index % 7, which is visibly wrong at Top 10/15/20.
const RANKED_BAR_COLORS = [
  ...CHART_COLORS,
  ...Array.from({ length: 20 - CHART_COLORS.length }, (_, i) =>
    `hsl(${Math.round((i * 360) / (20 - CHART_COLORS.length))}, 65%, 50%)`
  ),
];
// Aging severity colors: green (freshest/least concerning) through amber and
// orange to red (worst) -- 90+/60+ stay the exact same red as before, only
// the other buckets change. One lookup map per chart, used for BOTH the bars
// and the legend so they can never drift apart again.
const AGING_INVENTORY_ORDER = ['0-30 Days', '31-60 Days', '61-90 Days', '90+ Days'];
const AGING_INVENTORY_COLORS = { '0-30 Days': '#22c55e', '31-60 Days': '#f59e0b', '61-90 Days': '#f97316', '90+ Days': '#ef4444' };
// CHANGED: Aging Backlog now matches the backend's 3-bucket shipping_date
// split (Pending Due / Future Due / Past Due) instead of the old 5-bucket
// aging_days breakdown. "Pending Due" (shipping_date not yet decided) keeps
// the same distinct blue "Not Yet Due" used to have -- it's a status, not a
// point on the severity gradient. Future Due gets the "healthy" green, Past
// Due keeps the same red the worst bucket always used.
const AGING_BACKLOG_ORDER = ['Pending Due', 'Future Due', 'Past Due'];
const AGING_BACKLOG_COLORS = { 'Pending Due': '#0891b2', 'Future Due': '#22c55e', 'Past Due': '#ef4444' };
// Explicit colors for the known material-type categories (RM/WIP/FG) in the
// stacked "Monthly Valuation by Material Type" chart -- keeps each type a
// consistent, meaningful color regardless of alphabetical index order (which
// is how materialTypes is derived). Any type value not in this map falls
// back to CHART_COLORS by index, so the chart doesn't break if that set
// ever changes.
const MATERIAL_TYPE_COLORS = { FG: '#2563eb', RM: '#eab308', WIP: '#db2777' };

// Sub-pixel segments in a stacked bar (e.g. a material type worth a few
// hundred thousand against a chart scaled in the hundreds of millions)
// render at less than 1px tall and vanish entirely, even though the data is
// real and the tooltip shows it correctly. This shape override enforces a
// visible minimum height for any non-zero segment, anchoring its BOTTOM
// edge (so it still sits correctly on top of the segment below it) and
// only pushing its TOP edge up -- which can cause a small visual overlap
// with the segment directly above it for genuinely tiny values, a
// deliberate trade-off of "visible but slightly overlapping" over
// "invisible but pixel-accurate".
const MIN_STACK_SEGMENT_PX = 5;
const renderMinHeightSegment = (props) => {
  const { x, y, width, height, fill } = props;
  if (height > 0 && height < MIN_STACK_SEGMENT_PX) {
    return <rect x={x} y={y - (MIN_STACK_SEGMENT_PX - height)} width={width} height={MIN_STACK_SEGMENT_PX} fill={fill} stroke="#fff" strokeWidth={1} />;
  }
  return <rect x={x} y={y} width={width} height={height} fill={fill} stroke="#fff" strokeWidth={1} />;
};
// The backend's GROUP BY doesn't guarantee bucket order, so the bars can come
// back in any sequence (confirmed: Backlog was rendering as "16-30, 31-60,
// Not Yet Due, 0-15, 60+"). A left-to-right severity gradient only reads
// correctly if the buckets are actually in severity order, so this sorts by
// the fixed order above before the color scale is applied to anything.
const sortByFixedOrder = (data, order) => {
  if (!data) return [];
  return [...data].sort((a, b) => order.indexOf(a.label) - order.indexOf(b.label));
};

const formatYAxis = (value) => {
  if (!value && value !== 0) return "0";
  // maximumFractionDigits: 2 -- was unset, which defaults to 0 decimals in
  // compact notation (e.g. "315K" instead of "314.57K"), rounding away real
  // precision on every chart label/tooltip. No minimum forced, so a value
  // that compacts to an exact round number still reads as "300K", not
  // "300.00K" -- "up to two decimals", not padded to exactly two.
  return new Intl.NumberFormat('en-US', { notation: "compact", compactDisplay: "short", maximumFractionDigits: 2 }).format(value);
};

// The old version hardcoded a single year's worth of labels ('Jan 2026'..'Dec
// 2026'), so any month the backend returned outside that one year (e.g. all of
// 2025) was silently dropped instead of shown. This sorts whatever months the
// backend actually returned into chronological order - it doesn't invent
// zero-value months, since the backend's as-of/carry-forward logic already
// returns a real value for every month it has data for, and never returns
// months beyond today.
const MONTH_ORDER = { Jan: 0, Feb: 1, Mar: 2, Apr: 3, May: 4, Jun: 5, Jul: 6, Aug: 7, Sep: 8, Oct: 9, Nov: 10, Dec: 11 };
const sortMonthly = (data) => {
  const monthKey = (label) => {
    const [mon, year] = label.split(' ');
    return Number(year) * 12 + (MONTH_ORDER[mon] ?? 0);
  };
  return [...data].sort((a, b) => monthKey(a.label) - monthKey(b.label));
};

// INVENTORY ONLY: pivots the backend's {label, type, value} triples (one row
// per month per material_type: RM/WIP/FG) into recharts' stacked-bar shape --
// one object per month with each type as its own key, e.g.
// { label: 'Sep 2026', RM: 12000, WIP: 8000, FG: 5000, value: 20000 }.
// `types` is derived from whatever type values the backend actually returned
// (not hardcoded to 'RM'/'WIP'/'FG'), so this keeps working if that set ever
// changes. `value` is the row's total across all types -- kept only so
// ChartCardWrapper's existing table-view toggle (which reads a single
// row.value per category) still shows a sensible number for this chart
// without needing any changes to that shared component.
const pivotByType = (rows, types) => {
  const map = {};
  (rows || []).forEach((r) => {
    if (!map[r.label]) {
      map[r.label] = { label: r.label };
      types.forEach((t) => { map[r.label][t] = 0; });
    }
    map[r.label][r.type] = Number(r.value) || 0;
  });
  const list = Object.values(map).map((row) => ({
    ...row,
    value: types.reduce((sum, t) => sum + (row[t] || 0), 0),
  }));
  return sortMonthly(list);
};
// AGING / TOP-N: like pivotByType above, but keeps a caller-supplied row
// order (aging severity buckets, or the backend's Top-N rank order) instead
// of re-sorting chronologically -- pivotByType is monthly-only (its output
// always runs through sortMonthly).
const pivotByLabelOrder = (rows, types, orderedLabels) => {
  const map = {};
  (rows || []).forEach((r) => {
    if (!map[r.label]) {
      map[r.label] = { label: r.label };
      types.forEach((t) => { map[r.label][t] = 0; });
    }
    map[r.label][r.type] = Number(r.value) || 0;
  });
  const labels = orderedLabels || Object.keys(map);
  return labels.filter((l) => map[l]).map((label) => ({
    ...map[label],
    value: types.reduce((sum, t) => sum + (map[label][t] || 0), 0),
  }));
};

// Quarter <-> month mapping for the date dropdown. Labels from the backend
// are always "Mon YYYY" (e.g. "Jan 2026").
const QUARTER_MONTHS = { Q1: ['Jan', 'Feb', 'Mar'], Q2: ['Apr', 'May', 'Jun'], Q3: ['Jul', 'Aug', 'Sep'], Q4: ['Oct', 'Nov', 'Dec'] };

const currentYearStr = () => String(new Date().getFullYear());

// Builds { "2025": Set('Jan','Feb',...), "2026": Set(...) } from a monthly
// series so the dropdown knows which years/quarters/months actually have
// data (used to grey out empty ones) and what years exist at all.
const monthsByYear = (data) => {
  const map = {};
  (data || []).forEach((d) => {
    const [m, y] = d.label.split(' ');
    if (!map[y]) map[y] = new Set();
    map[y].add(m);
  });
  return map;
};

// Narrows an already-fetched multi-year monthly series down to a year, a
// quarter within a year, or a single month within a year. Purely client-side
// -- the backend now always returns full history in one call, so switching
// the dropdown just re-slices that array instead of a new network request.
// INVENTORY ONLY: a month with no matching row here means "nothing was
// recounted that month", NOT zero stock -- the backend's carry-forward logic
// already handles that correctly, so this must never invent a $0 point.
const filterMonthlyByDate = (data, dateFilter) => {
  if (!data || !dateFilter || dateFilter.type === 'all') return data || [];
  const yearOf = (label) => label.split(' ')[1];
  const monthOf = (label) => label.split(' ')[0];
  if (dateFilter.type === 'year') {
    return data.filter((d) => yearOf(d.label) === String(dateFilter.year));
  }
  if (dateFilter.type === 'quarter') {
    const months = QUARTER_MONTHS[dateFilter.quarter];
    return data.filter((d) => yearOf(d.label) === String(dateFilter.year) && months.includes(monthOf(d.label)));
  }
  if (dateFilter.type === 'month') {
    return data.filter((d) => yearOf(d.label) === String(dateFilter.year) && monthOf(d.label) === dateFilter.month);
  }
  return data;
};

// Ordered month abbreviations, derived from MONTH_ORDER so there's one source
// of truth instead of a second hardcoded list that could drift out of sync.
const MONTH_NAMES = Object.keys(MONTH_ORDER);

// Fills in $0 for any requested "Mon YYYY" label the backend didn't return a
// row for -- correct for Backlog (a month with literally no scheduled orders
// really is $0), and specifically NOT reused for Inventory (see note above).
const zeroFillLabels = (data, labels) => {
  const map = {};
  (data || []).forEach((d) => { map[d.label] = d.value; });
  return labels.map((label) => ({ label, value: map[label] || 0 }));
};

// BACKLOG ONLY: shared by the 'rolling' and 'year' (current/future year)
// cases below -- trims trailing zero-value labels off the end of a label
// list once nothing further out has any real data yet (e.g. only Sep-Mar
// have real backlog, so this stops there instead of padding out to a full
// 12/Dec of zeros). Only trims from the END: any zero label that falls
// BEFORE the last one with real data is kept, since a temporary gap
// surrounded by real data is meaningful, not padding. Falls back to the
// full label list if NONE of them have any data at all, so the chart never
// collapses to nothing.
const trimTrailingZeros = (data, labels) => {
  const presentLabels = new Set((data || []).map((d) => d.label));
  let lastIndexWithData = -1;
  labels.forEach((label, i) => { if (presentLabels.has(label)) lastIndexWithData = i; });
  return lastIndexWithData === -1 ? labels : labels.slice(0, lastIndexWithData + 1);
};

// The default Backlog view: current month + next 11, always exactly 12
// points, zero-filled. Replaces the old "Jan-Dec of the current year"
// default, which always included already-elapsed months (e.g. still showing
// January in September) -- this starts from wherever "now" actually is and
// only looks forward, which is what a backlog fulfillment schedule should show.
const rollingTwelveMonthLabels = () => {
  const now = new Date();
  const labels = [];
  for (let i = 0; i < 12; i++) {
    const d = new Date(now.getFullYear(), now.getMonth() + i, 1);
    labels.push(`${MONTH_NAMES[d.getMonth()]} ${d.getFullYear()}`);
  }
  return labels;
};

// BACKLOG ONLY: like filterMonthlyByDate above, but zero-fills every case
// (rolling window, a specific year, a specific quarter, a specific month) so
// the chart always shows a complete, evenly-spaced timeline instead of
// silently skipping months with nothing scheduled yet.
const filterBacklogMonthly = (data, dateFilter) => {
  if (!data) return [];
  if (!dateFilter || dateFilter.type === 'rolling') {
    return zeroFillLabels(data, trimTrailingZeros(data, rollingTwelveMonthLabels()));
  }
  if (dateFilter.type === 'all') return data;
  if (dateFilter.type === 'pastDue') {
    const now = new Date();
    const currentMonthStart = new Date(now.getFullYear(), now.getMonth(), 1);
    return (data || []).filter((d) => {
      const [m, y] = d.label.split(' ');
      return new Date(Number(y), MONTH_ORDER[m], 1) < currentMonthStart;
    });
  }
   if (dateFilter.type === 'year') {
    const now = new Date();
    const selectedYear = Number(dateFilter.year);
    const isCurrentYear = selectedYear === now.getFullYear();
    const isPastYear = selectedYear < now.getFullYear();
    const monthsForYear = isCurrentYear ? MONTH_NAMES.slice(now.getMonth()) : MONTH_NAMES;
    const yearLabels = monthsForYear.map((m) => `${m} ${dateFilter.year}`);
    // Only trim for the current year or a future year -- a fully-elapsed
    // past year's zero months are real closed-out history (there simply
    // was no backlog that month), not "not booked yet", so those are shown
    // in full rather than trimmed away.
    const finalLabels = isPastYear ? yearLabels : trimTrailingZeros(data, yearLabels);
    return zeroFillLabels(data, finalLabels);
  }
  if (dateFilter.type === 'quarter') {
    return zeroFillLabels(data, QUARTER_MONTHS[dateFilter.quarter].map((m) => `${m} ${dateFilter.year}`));
  }
  if (dateFilter.type === 'month') {
    return zeroFillLabels(data, [`${dateFilter.month} ${dateFilter.year}`]);
  }
  return data;
};

// Small colored-swatch legend for charts where each bar/slice is individually
// colored via <Cell> instead of one flat series color. Recharts' built-in
// <Legend> only knows the <Bar>'s own single `fill` (unset here, since color
// comes from the Cells) -- so its default swatch renders as a mismatched
// default/black square regardless of the real bar colors. This renders one
// swatch per category instead, using the exact same color values already
// used for the bars, so the legend always matches what's actually drawn.
const CategoryLegend = ({ items }) => (
  <div style={{ display: 'flex', flexWrap: 'wrap', justifyContent: 'center', gap: '14px', paddingTop: '20px', width: '100%' }}>
    {(items || []).map((item) => (
      <div key={item.label} style={{ display: 'flex', alignItems: 'center', gap: '6px', fontSize: '0.85rem', color: '#431407' }}>
        <span style={{ width: '10px', height: '10px', borderRadius: '2px', backgroundColor: item.color, display: 'inline-block', flexShrink: 0 }} />
        {item.label}
      </div>
    ))}
  </div>
);

// Hierarchical date filter: Years at the top, each expandable via "+" into
// Q1..Q4, each of those further expandable via "+" into its 3 months.
// Clicking a row's label selects at that level (whole year / whole quarter /
// single month); the "+" only expands, it doesn't select. Anything with no
// data at all (e.g. Q4 for the inventory chart, which currently only ever
// reaches August) is greyed out and unselectable, so the shape of the full
// year/timeline stays visible either way.
// Two opt-in props (both default off, so Inventory's usage is byte-for-byte
// unchanged): `rollingOption` adds a "Next 12 Months" row above "All Years"
// (Backlog's new default); `allowEmptyYears` lets years with zero real data
// still be clicked (e.g. next year, before any orders exist for it yet) --
// picking one just shows a zero-filled chart instead of being blocked.
// `showAllYearsOption` defaults to true (Inventory keeps it -- genuinely
// useful there, since it has real multi-year history to show). Backlog turns
// it off: with the current year excluded from individual selection (see
// availableYears below), "All Years" would have been the one remaining way
// to pull 2026's already-elapsed months back in -- exactly the loophole that
// change was meant to close, and with no second full past year of backlog
// data to make it meaningfully different from "Next 12 Months" + next year,
// it wasn't adding anything real.
// Shared with the individual chart cards below (via ChartCardWrapper's
// dateLabel prop) so every chart can show which date scope it's currently
// reflecting, using the exact same wording as the dropdown button itself --
// factored out once here instead of two separate places that could drift
// out of sync with each other.
const dateFilterLabel = (value) => (
  value.type === 'rolling' ? 'Next 12 Months'
  : value.type === 'pastDue' ? 'Past Due'
  : value.type === 'all' ? 'All Years'
  : value.type === 'year' ? String(value.year)
  : value.type === 'quarter' ? `${value.quarter} ${value.year}`
  : `${value.month} ${value.year}`
);

function DateFilterDropdown({ value, onChange, availableMonths, availableYears, rollingOption, pastDueOption, allowEmptyYears, showAllYearsOption = true }) {
  const [open, setOpen] = useState(false);
  const [expandedYear, setExpandedYear] = useState(null);
  const [expandedQuarter, setExpandedQuarter] = useState(null);
  const rootRef = useRef(null);

  useEffect(() => {
    const onClickOutside = (e) => {
      if (rootRef.current && !rootRef.current.contains(e.target)) {
        setOpen(false);
        setExpandedYear(null);
        setExpandedQuarter(null);
      }
    };
    document.addEventListener('mousedown', onClickOutside);
    return () => document.removeEventListener('mousedown', onClickOutside);
  }, []);

  const label = dateFilterLabel(value);

  const yearHasData = (y) => allowEmptyYears || (!!availableMonths[y] && availableMonths[y].size > 0);
  const quarterHasData = (y, q) => !!availableMonths[y] && QUARTER_MONTHS[q].some((m) => availableMonths[y].has(m));
  const monthHasData = (y, m) => !!availableMonths[y] && availableMonths[y].has(m);

  const select = (next) => {
    onChange(next);
    setOpen(false);
    setExpandedYear(null);
    setExpandedQuarter(null);
  };

  return (
    <div ref={rootRef} style={{ position: 'relative' }}>
      <button type="button" onClick={() => setOpen((o) => !o)} style={{ ...styles.select, cursor: 'pointer', display: 'flex', alignItems: 'center', gap: '6px', minWidth: '110px', justifyContent: 'space-between' }}>
        {label} <span style={{ fontSize: '0.7rem' }}>▾</span>
      </button>
      {open && (
        <div style={styles.dateDropdownPanel}>
          {rollingOption && (
            <div style={{ ...styles.dateDropdownRow, fontWeight: value.type === 'rolling' ? 700 : 500 }} onClick={() => select({ type: 'rolling' })}>
              Next 12 Months
            </div>
          )}
          {pastDueOption && (
            <div style={{ ...styles.dateDropdownRow, fontWeight: value.type === 'pastDue' ? 700 : 500, color: value.type === 'pastDue' ? '#b91c1c' : undefined }} onClick={() => select({ type: 'pastDue' })}>
              Past Due
            </div>
          )}
          {showAllYearsOption && (
            <div style={{ ...styles.dateDropdownRow, fontWeight: value.type === 'all' ? 700 : 500 }} onClick={() => select({ type: 'all' })}>
              All Years
            </div>
          )}
          {availableYears.map((y) => {
            const yEnabled = yearHasData(y);
            return (
              <div key={y}>
                <div style={{ ...styles.dateDropdownRow, opacity: yEnabled ? 1 : 0.4 }}>
                  <span
                    style={{ flex: 1, cursor: yEnabled ? 'pointer' : 'default', fontWeight: value.type === 'year' && String(value.year) === y ? 700 : 500 }}
                    onClick={() => yEnabled && select({ type: 'year', year: y })}
                  >
                    {y}
                  </span>
                  <button
                    type="button"
                    onClick={(e) => { e.stopPropagation(); setExpandedYear(expandedYear === y ? null : y); setExpandedQuarter(null); }}
                    style={styles.dateDropdownExpandBtn}
                    title={expandedYear === y ? 'Collapse quarters' : 'Show quarters'}
                  >
                    {expandedYear === y ? '−' : '+'}
                  </button>
                </div>
                {expandedYear === y && (
                  <div style={{ paddingLeft: '14px' }}>
                    {Object.keys(QUARTER_MONTHS).map((q) => {
                      const qEnabled = quarterHasData(y, q);
                      const qKey = `${y}-${q}`;
                      return (
                        <div key={q}>
                          <div style={{ ...styles.dateDropdownRow, opacity: qEnabled ? 1 : 0.4 }}>
                            <span
                              style={{ flex: 1, cursor: qEnabled ? 'pointer' : 'default', fontWeight: value.type === 'quarter' && value.quarter === q && String(value.year) === y ? 700 : 500 }}
                              onClick={() => qEnabled && select({ type: 'quarter', year: y, quarter: q })}
                            >
                              {q}
                            </span>
                            <button
                              type="button"
                              onClick={(e) => { e.stopPropagation(); setExpandedQuarter(expandedQuarter === qKey ? null : qKey); }}
                              style={styles.dateDropdownExpandBtn}
                              title={expandedQuarter === qKey ? 'Collapse months' : 'Show months'}
                            >
                              {expandedQuarter === qKey ? '−' : '+'}
                            </button>
                          </div>
                          {expandedQuarter === qKey && (
                            <div style={{ paddingLeft: '14px' }}>
                              {QUARTER_MONTHS[q].map((m) => {
                                const mEnabled = monthHasData(y, m);
                                return (
                                  <div
                                    key={m}
                                    style={{ ...styles.dateDropdownRow, opacity: mEnabled ? 1 : 0.4, cursor: mEnabled ? 'pointer' : 'default', fontWeight: value.type === 'month' && value.month === m && String(value.year) === y ? 700 : 400 }}
                                    onClick={() => mEnabled && select({ type: 'month', year: y, month: m })}
                                  >
                                    {m}
                                  </div>
                                );
                              })}
                            </div>
                          )}
                        </div>
                      );
                    })}
                  </div>
                )}
              </div>
            );
          })}
        </div>
      )}
    </div>
  );
}

// Reusable Top/Worst toggle + count selector, rendered in a chart's header
// via ChartCardWrapper's headerExtra slot. Direction flips the SQL's sort
// order (best-performing vs worst-performing); count is capped at 20 both
// here and defensively again on the backend. maxSafeLimit (from the
// backend's topLimitMeta) further trims the option list so High and Low
// can never overlap for a small distinct pool -- see safe-N guard.
const TOP_LIMIT_OPTIONS = [3, 5, 10, 15, 20];
const TopWorstControls = ({ direction, onDirectionChange, limit, onLimitChange, maxSafeLimit, poolSize }) => {
  const options = maxSafeLimit
    ? TOP_LIMIT_OPTIONS.filter((n) => n <= maxSafeLimit)
    : TOP_LIMIT_OPTIONS;
  // Edge case: pool so small even the smallest preset (3) exceeds
  // maxSafeLimit -- offer the real safe number itself (e.g. 1) instead of
  // silently falling back to the smallest preset, which would show "3" in
  // the dropdown while the actual applied limit is 1 (a real mismatch: the
  // browser can't select an option that isn't in the list, so it displays
  // the first one instead, even though React's state is correctly 1).
  const safeOptions = options.length > 0 ? options : [maxSafeLimit || TOP_LIMIT_OPTIONS[0]];
  const isLimited = maxSafeLimit && maxSafeLimit < 20 && poolSize;

  return (
    <div style={{ display: 'flex', alignItems: 'center', gap: '6px' }}>
      <button
        type="button"
        onClick={() => onDirectionChange('top')}
        style={{ ...styles.topToggleBtn, backgroundColor: direction === 'top' ? '#fff7ed' : '#ffffff', color: direction === 'top' ? '#ea580c' : '#9a9a9a', borderColor: direction === 'top' ? '#fdba74' : '#fed7aa' }}
        title="Show highest values"
      >
        High
      </button>
      <button
        type="button"
        onClick={() => onDirectionChange('worst')}
        style={{ ...styles.topToggleBtn, backgroundColor: direction === 'worst' ? '#fee2e2' : '#ffffff', color: direction === 'worst' ? '#b91c1c' : '#9a9a9a', borderColor: direction === 'worst' ? '#fca5a5' : '#fed7aa' }}
        title="Show lowest values"
      >
        Low
      </button>
      <select
        value={limit}
        onChange={(e) => onLimitChange(Number(e.target.value))}
        style={styles.topLimitSelect}
        title={isLimited ? `Limited to ${maxSafeLimit} -- only ${poolSize} total` : "How many to show"}
      >
        {safeOptions.map((n) => <option key={n} value={n}>{n}</option>)}
      </select>
      {isLimited && (
        <span style={{ fontSize: '0.7rem', color: '#9a9a9a' }} title={`Only ${poolSize} total -- higher counts would make High and Low overlap`}>
          Limited to {maxSafeLimit}
        </span>
      )}
    </div>
  );
};

// Sum of whatever's actually drawn in a donut right now -- e.g. for a "Top 5"
// pie this is the total of just those 5 slices, not some broader grand total,
// since that's what "total of that pie's blocks" means.
const sumPieValues = (data) => (data || []).reduce((sum, d) => sum + (Number(d.value) || 0), 0);
// Replaces the donut/pie pattern for the 3 "Top N" charts -- pie labels got
// congested and started overlapping at higher item counts (10/15/20). Renders
// rows in whatever order the data already arrives in (Top/Worst direction and
// sorting are resolved server-side; this component just draws what it's
// given). Bar widths are relative to the largest value in the CURRENT data
// set, recomputed from the actual data passed in -- so widths stay correct
// as the Top-N count or Top/Worst toggle changes what's shown, not pinned to
// a stale or hardcoded max.

const RankedBarList = ({ data, types }) => {
  const items = data || [];
  const safeTypes = Array.isArray(types) ? types : [];
  const maxValue = items.reduce((max, d) => Math.max(max, Number(d.value) || 0), 0);
  return (
    <div style={styles.rankedListContainer}>
      {safeTypes.length > 0 && (
        <CategoryLegend items={safeTypes.map((t) => ({ label: t, color: MATERIAL_TYPE_COLORS[t] || '#9ca3af' }))} />
      )}
      {items.map((item, index) => {
        const total = Number(item.value) || 0;
        const totalPct = maxValue > 0 ? total / maxValue * 100 : 0;
        return (
          <div key={item.label} style={styles.rankedRow}>
            <span style={styles.rankedLabel} title={item.label}>{index + 1}. {item.label}</span>
            <div style={styles.rankedBarTrack}>
              {safeTypes.length > 0 ? (
                <div style={{ display: 'flex', width: `${totalPct}%`, height: '100%' }}>
                  {safeTypes.map((t) => {
                    const segValue = Number(item[t]) || 0;
                    const segPct = total > 0 ? segValue / total * 100 : 0;
                    return (
                      <div
                        key={t}
                        title={`${t}: ${formatYAxis(item[t])}`}
                        style={{
                          height: '100%',
                          width: `${segPct}%`,
                          minWidth: segValue > 0 ? '4px' : 0,
                          backgroundColor: MATERIAL_TYPE_COLORS[t] || '#9ca3af',
                          borderRight: segValue > 0 ? '1px solid rgba(255,255,255,0.7)' : 'none',
                        }}
                      />
                    );
                  })}
                </div>
              ) : (
                <div style={{ ...styles.rankedBarFill, width: `${totalPct}%`, backgroundColor: RANKED_BAR_COLORS[index % RANKED_BAR_COLORS.length] }} />
              )}
            </div>
            <span style={styles.rankedValue}>{formatYAxis(item.value)}</span>
          </div>
        );
      })}
    </div>
  );
};

const ChartCardWrapper = ({ title, data, children, headerExtra, categoryLabel = 'Category', fullWidth, stackedColumns, dateLabel, othersRow }) => {
  const [isTableView, setIsTableView] = useState(false);
  // TABLE VIEW ONLY: optional "Others" row (sum of everything outside the
  // Top-N) is appended after the ranked rows, so the Total row below it
  // becomes the grand total. The chart itself never sees this row.
  const tableData = othersRow ? [...(data || []), othersRow] : data;

  return (
    <div style={fullWidth ? { ...styles.chartCard, gridColumn: '1 / -1' } : styles.chartCard}>
      <div style={styles.chartHeader}>
        <div>
          <h3 style={styles.chartTitle}>{title}</h3>
          {dateLabel && <div style={styles.chartDateBadge}>{dateLabel}</div>}
        </div>
        <div style={{ display: 'flex', alignItems: 'center', gap: '10px' }}>
          {headerExtra}
          <button 
            onClick={() => setIsTableView(!isTableView)} 
            style={styles.iconToggleBtn} 
            title={isTableView ? "Switch to Chart" : "Switch to Data Grid"}
          >
            {isTableView ? <BarChart3 size={18} /> : <TableProperties size={18} />}
          </button>
        </div>
      </div>
      
      {isTableView ? (
        <div style={styles.tableContainer}>
          <table style={styles.dataTable}>
            {stackedColumns && stackedColumns.length > 0 ? (
              // Per-type breakdown table (only used when the caller passes
              // stackedColumns, e.g. Monthly Valuation by Material Type) --
              // one column per type, plus a row-total column on the right and
              // a column-total (and grand-total) row on the bottom. Charts
              // that don't pass stackedColumns never hit this branch, so
              // their table view is untouched -- see the else branch below,
              // which is the original single-value table, unchanged.
              <>
                <thead>
                  <tr>
                    <th style={styles.th}>{categoryLabel}</th>
                    {stackedColumns.map((col) => <th key={col} style={styles.th}>{col}</th>)}
                    <th style={styles.th}>Total</th>
                  </tr>
                </thead>
                <tbody>
                  {tableData && tableData.map((row, idx) => (
                    <tr key={idx} style={{ borderBottom: '1px solid #fed7aa' }}>
                      <td style={styles.td}>{row.label}</td>
                      {stackedColumns.map((col) => (
                        <td key={col} style={styles.td}>${(Number(row[col]) || 0).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}</td>
                      ))}
                      <td style={styles.td}>${(Number(row.value) || 0).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}</td>
                    </tr>
                  ))}
                </tbody>
                {tableData && tableData.length > 0 && (
                  <tfoot>
                    <tr style={styles.tableTotalRow}>
                      <td style={styles.tableTotalCell}>Total</td>
                      {stackedColumns.map((col) => (
                        <td key={col} style={styles.tableTotalCell}>${tableData.reduce((sum, row) => sum + (Number(row[col]) || 0), 0).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}</td>
                      ))}
                      <td style={styles.tableTotalCell}>${tableData.reduce((sum, row) => sum + (Number(row.value) || 0), 0).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}</td>
                    </tr>
                  </tfoot>
                )}
              </>
            ) : (
              <>
                <thead>
                  <tr>
                    <th style={styles.th}>{categoryLabel}</th>
                    <th style={styles.th}>Total Value (USD)</th>
                  </tr>
                </thead>
                <tbody>
                  {tableData && tableData.map((row, idx) => (
                    <tr key={idx} style={{ borderBottom: '1px solid #fed7aa' }}>
                      <td style={styles.td}>{row.label}</td>
                      <td style={styles.td}>{typeof row.value === 'number' ? `$${row.value.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}` : row.value}</td>
                    </tr>
                  ))}
                </tbody>
                {tableData && tableData.length > 0 && (
                  <tfoot>
                    <tr style={styles.tableTotalRow}>
                      <td style={styles.tableTotalCell}>Total</td>
                      <td style={styles.tableTotalCell}>${tableData.reduce((sum, row) => sum + (Number(row.value) || 0), 0).toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })}</td>
                    </tr>
                  </tfoot>
                )}
              </>
            )}
          </table>
        </div>
      ) : (
        children
      )}
    </div>
  );
};

function InventoryDashboard() {
  const [filters, setFilters] = useState({ region: 'All', plantCountry: 'All', plant: 'All', materialType: 'All', materialName: 'All' });
  const [options, setOptions] = useState({ regions: [], countries: [], plants: [], materialTypes: [], materialNames: [] });
    const [data, setData] = useState({ kpis: [], monthlyValuation: [], agingInventory: [], topMoney: [], byMaterialType: [], monthlyByMaterialType: [] });
  const [dateFilter, setDateFilter] = useState({ type: 'year', year: currentYearStr() });
  const [topDirection, setTopDirection] = useState('top');
  const [topLimit, setTopLimit] = useState(5);

  // Filter-resolution and data-fetch are sequenced in ONE effect instead of two
  // parallel ones. Previously, changing e.g. Plant fired a data fetch with the
  // raw (possibly self-contradictory) filters -- like plant='Cork Plant' still
  // paired with a stale region='NAR' -- at the same moment a separate effect
  // was resolving that contradiction. That race could momentarily send a
  // combination matching zero rows, flashing empty charts before the corrected
  // filters kicked in a moment later. Now: resolve first: if the resolver had
  // to correct anything, apply the correction and stop -- this effect will
  // re-run automatically with the now-consistent filters. Only fetch dashboard
  // data once the filters are confirmed self-consistent.
  useEffect(() => {
    const controller = new AbortController();
    const run = async () => {
      try {
        const res = await axios.get('http://localhost:8080/api/dashboard/inventory/filters', { params: filters, signal: controller.signal });
        setOptions(res.data);

        let newFilters = { ...filters };
        let hasChanges = false;

        if (res.data.resolvedRegion && res.data.resolvedRegion !== filters.region) {
          newFilters.region = res.data.resolvedRegion;
          hasChanges = true;
        }
        if (res.data.resolvedCountry && res.data.resolvedCountry !== filters.plantCountry) {
          newFilters.plantCountry = res.data.resolvedCountry;
          hasChanges = true;
        }
        if (res.data.resolvedType && res.data.resolvedType !== filters.materialType) {
          newFilters.materialType = res.data.resolvedType;
          hasChanges = true;
        }

        if (filters.plantCountry !== 'All' && !res.data.countries.includes(filters.plantCountry)) {
          newFilters.plantCountry = 'All';
          hasChanges = true;
        }
        if (filters.plant !== 'All' && !res.data.plants.includes(filters.plant)) {
          newFilters.plant = 'All';
          hasChanges = true;
        }
        if (filters.materialType !== 'All' && !res.data.materialTypes.includes(filters.materialType)) {
          newFilters.materialType = 'All';
          hasChanges = true;
        }
        if (filters.materialName !== 'All' && !res.data.materialNames.includes(filters.materialName)) {
          newFilters.materialName = 'All';
          hasChanges = true;
        }

        if (hasChanges) {
          setFilters(newFilters);
          return; // don't fetch data with the stale combo -- effect re-runs with the corrected filters
        }

                const dataRes = await axios.get('http://localhost:8080/api/dashboard/inventory', {
   params: {
     ...filters, topDirection, topLimit,
     dateType: dateFilter.type, dateYear: dateFilter.year, dateQuarter: dateFilter.quarter, dateMonth: dateFilter.month,
   },
   signal: controller.signal,
 });
        setData({ ...dataRes.data, monthlyValuation: sortMonthly(dataRes.data.monthlyValuation || []) });
      } catch (error) { if (!axios.isCancel(error)) console.error('Error fetching inventory dashboard:', error); }
    };
    run();
    return () => controller.abort();
  }, [filters.region, filters.plantCountry, filters.plant, filters.materialType, filters.materialName, topDirection, topLimit, dateFilter]);
  // Auto-correct topLimit if a filter change shrank the pool below the
  // currently selected count (e.g. switching to a region with fewer plants).
  useEffect(() => {
    const meta = data?.topLimitMeta?.[0];
    if (meta?.maxSafeLimit && topLimit > meta.maxSafeLimit) {
      setTopLimit(meta.maxSafeLimit);
    }
  }, [data?.topLimitMeta]);

   const availableMonths = useMemo(() => monthsByYear(data.monthlyValuation), [data.monthlyValuation]);
  const availableYears = useMemo(() => Object.keys(availableMonths).sort((a, b) => b - a), [availableMonths]);
  const filteredMonthly = useMemo(() => filterMonthlyByDate(data.monthlyValuation, dateFilter), [data.monthlyValuation, dateFilter]);
  const materialTypes = useMemo(() => {
    const set = new Set();
    (data.monthlyByMaterialType || []).forEach((r) => set.add(r.type));
    return Array.from(set).sort();
  }, [data.monthlyByMaterialType]);
  const agingByType = useMemo(() => pivotByLabelOrder(data.agingInventory, materialTypes, AGING_INVENTORY_ORDER), [data.agingInventory, materialTypes]);
   const topMoneyStacked = useMemo(
  () => pivotByLabelOrder(data.topMoneyByType, materialTypes, (data.topMoney || []).map((d) => d.label)),
  [data.topMoneyByType, data.topMoney, materialTypes]
);
  const topMoneyOthersRow = useMemo(() => {
    const rows = data.topMoneyOthersByType || [];
    if (rows.length === 0) return null;
    const row = { label: 'Others' };
    materialTypes.forEach((t) => { row[t] = 0; });
    rows.forEach((r) => { row[r.type] = Number(r.value) || 0; });
    row.value = materialTypes.reduce((sum, t) => sum + (row[t] || 0), 0);
    return row;
  }, [data.topMoneyOthersByType, materialTypes]);
  const monthlyValuationByType = useMemo(() => filterMonthlyByDate(pivotByType(data.monthlyByMaterialType, materialTypes), dateFilter), [data.monthlyByMaterialType, materialTypes, dateFilter]);
  const handleFilterChange = (e) => {
    const { name, value } = e.target;
    setFilters(prev => {
      const next = { ...prev, [name]: value };
      if (name === 'region') {
         next.plantCountry = 'All'; next.plant = 'All'; next.materialType = 'All'; next.materialName = 'All';
      } else if (name === 'plantCountry') {
         next.plant = 'All'; next.materialType = 'All'; next.materialName = 'All';
      } else if (name === 'plant') {
         next.materialType = 'All'; next.materialName = 'All';
      } else if (name === 'materialType') {
         next.materialName = 'All';
      }
      return next;
    });
  };

    const handleResetFilters = () => {
    setFilters({ region: 'All', plantCountry: 'All', plant: 'All', materialType: 'All', materialName: 'All' });
    setDateFilter({ type: 'year', year: currentYearStr() });
  };

   const totalUsd = data.kpis?.[0]?.total_usd || 0;
  const uniqueMaterials = data.kpis?.[0]?.unique_materials || 0;

  // RM/WIP segments are often too thin to hold readable text inside them, so
  // instead of labelling each segment individually, this prints all three
  // values (FG/RM/WIP) as small stacked lines just above the top of that
  // month's bar -- one line per type, colored to match its segment, ordered
  // top-of-stack-first so the line order visually matches the bar's color
  // order top to bottom. Attached to only the topmost bar (the last type in
  // materialTypes), so it renders once per month, not once per segment.
    const renderTopValuesLabel = (props) => {
    const { x, y, width, index } = props;
    const row = monthlyValuationByType[index];
    if (!row || materialTypes.length === 0) return null;
    return (
      <>
        <text x={x + width / 2} y={y - 6 - materialTypes.length * 12} textAnchor="middle" fill="#1e293b" fontSize="11" fontWeight="800">
          {`Total: ${formatYAxis(row.value)}`}
        </text>
        {materialTypes.slice().reverse().map((t, i) => (
          <text key={t} x={x + width / 2} y={y - 6 - i * 12} textAnchor="middle" fill={MATERIAL_TYPE_COLORS[t] || '#9a3412'} fontSize="10" fontWeight="700">
            {`${t}: ${formatYAxis(row[t])}`}
          </text>
        ))}
      </>
    );
  };

  // Aging's equivalent of renderTopValuesLabel above, but hosted on the
  // invisible total Line instead of a Bar segment (see the ComposedChart
  // below) -- a Line always plots a point for every bucket regardless of
  // whether any one material type is exactly 0 for it, which a Bar-attached
  // label would silently skip. Props here come from a Line point, not a Bar
  // rect, so there's no `width` to center within -- x is already the
  // point's own x-position.
  const renderAgingTopValuesLabel = (props) => {
    const { x, y, index } = props;
    const row = agingByType[index];
    if (!row || materialTypes.length === 0) return null;
    return (
      <>
        <text x={x} y={y - 6 - materialTypes.length * 12} textAnchor="middle" fill="#1e293b" fontSize="11" fontWeight="800">
          {`Total: ${formatYAxis(row.value)}`}
        </text>
        {materialTypes.slice().reverse().map((t, i) => (
          <text key={t} x={x} y={y - 6 - i * 12} textAnchor="middle" fill={MATERIAL_TYPE_COLORS[t] || '#9a3412'} fontSize="10" fontWeight="700">
            {`${t}: ${formatYAxis(row[t])}`}
          </text>
        ))}
      </>
    );
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: '24px' }}>
      <div style={styles.filterCard}>
        <div style={{ display: 'flex', gap: '24px', flex: 1, flexWrap: 'wrap' }}>
            <div style={styles.filterGroup}>
            <label style={styles.filterLabel}>Region:</label>
            <select name="region" value={filters.region} onChange={handleFilterChange} style={styles.select}>
                <option value="All">All Regions</option>
                {options.regions && options.regions.map((reg) => <option key={reg} value={reg}>{reg}</option>)}
            </select>
            </div>
            <div style={styles.filterGroup}>
            <label style={styles.filterLabel}>Country:</label>
            <select name="plantCountry" value={filters.plantCountry} onChange={handleFilterChange} style={styles.select}>
                <option value="All">All Countries</option>
                {options.countries && options.countries.map((ctry) => <option key={ctry} value={ctry}>{ctry}</option>)}
            </select>
            </div>
            <div style={styles.filterGroup}>
            <label style={styles.filterLabel}>Plant:</label>
            <select name="plant" value={filters.plant} onChange={handleFilterChange} style={styles.select}>
                <option value="All">All Plants</option>
                {options.plants && options.plants.map((plant) => <option key={plant} value={plant}>{plant}</option>)}
            </select>
            </div>
            <div style={styles.filterGroup}>
            <label style={styles.filterLabel}>Type:</label>
            <select name="materialType" value={filters.materialType} onChange={handleFilterChange} style={styles.select}>
                <option value="All">All Types</option>
                {options.materialTypes && options.materialTypes.map((mat) => <option key={mat} value={mat}>{mat}</option>)}
            </select>
            </div>
            <div style={styles.filterGroup}>
            <label style={styles.filterLabel}>Material:</label>
            <select name="materialName" value={filters.materialName} onChange={handleFilterChange} style={styles.select}>
                <option value="All">All Materials</option>
                {options.materialNames && options.materialNames.map((mat) => <option key={mat} value={mat}>{mat}</option>)}
            </select>
            </div>
            <div style={styles.filterGroup}>
            <label style={styles.filterLabel}>Date:</label>
                        <DateFilterDropdown value={dateFilter} onChange={setDateFilter} availableMonths={availableMonths} availableYears={availableYears} />
            </div>
        </div>
        <button type="button" onClick={handleResetFilters} style={styles.iconToggleBtn} title="Reset all filters">
          <RefreshCw size={18} />
        </button>
      </div>

      <div style={styles.kpiContainer}>
        <div style={styles.kpiCard}>
          <div style={styles.kpiIconWrapper}><DollarSign size={24} color="#ea580c"/></div>
          <div>
            <div style={styles.kpiLabel}>Total Inventory Value</div>
            <div style={styles.kpiValue}>${formatYAxis(totalUsd)}</div>
          </div>
        </div>
        <div style={styles.kpiCard}>
          <div style={styles.kpiIconWrapper}><Package size={24} color="#ea580c"/></div>
          <div>
            <div style={styles.kpiLabel}>Unique Materials in Stock</div>
            <div style={styles.kpiValue}>{uniqueMaterials}</div>
          </div>
        </div>
      </div>

      <div style={styles.quadrantGrid}>
         <ChartCardWrapper title="Monthly Valuation by Material Type" data={monthlyValuationByType} categoryLabel="Month" fullWidth={true} stackedColumns={materialTypes} dateLabel={dateFilterLabel(dateFilter)}>
    <ResponsiveContainer width="100%" height={360}>
     <ComposedChart data={monthlyValuationByType} margin={{ top: 130, left: 10, bottom: 35, right: 20 }}>
        <CartesianGrid strokeDasharray="3 3" stroke="#fed7aa" />
        <XAxis dataKey="label" stroke="#9a3412" angle={-45} textAnchor="end" height={60} tickMargin={5} />
        <YAxis width={80} tickFormatter={formatYAxis} stroke="#9a3412" domain={[0, (dataMax) => Math.ceil(dataMax * 1.08)]} />
        <Tooltip formatter={formatYAxis} />
        <Legend verticalAlign="top" align="center" height={20} wrapperStyle={{ top: 0, paddingBottom: 0 }} />
        {materialTypes.map((type, index) => (
          <Bar key={type} dataKey={type} stackId="materialType" name={type} fill={MATERIAL_TYPE_COLORS[type] || CHART_COLORS[index % CHART_COLORS.length]} shape={renderMinHeightSegment}>
            {index === materialTypes.length - 1 && <LabelList content={renderTopValuesLabel} />}
          </Bar>
        ))}
        <Line type="monotone" dataKey="value" stroke="#1e293b" strokeWidth={3} name="Grand Total" dot={{ r: 3 }} legendType="none" />
      </ComposedChart>
    </ResponsiveContainer>
  </ChartCardWrapper>
       
 <ChartCardWrapper title="Aging Inventory Breakdown" data={agingByType} categoryLabel="Aging Bucket" stackedColumns={materialTypes} dateLabel={dateFilterLabel(dateFilter)}>
    <ResponsiveContainer width="100%" height={360}>
     <ComposedChart data={agingByType} margin={{ top: 80, left: 10, bottom: 20, right: 20 }}>
        <CartesianGrid strokeDasharray="3 3" stroke="#fed7aa" />
        <XAxis dataKey="label" stroke="#9a3412" />
        <YAxis width={80} tickFormatter={formatYAxis} stroke="#9a3412" domain={[0, (dataMax) => Math.ceil(dataMax * 1.3)]} />
        <Tooltip formatter={formatYAxis} />
        <Legend
          content={() => (
         <CategoryLegend items={materialTypes.map((t, i) => ({ label: t, color: MATERIAL_TYPE_COLORS[t] || CHART_COLORS[i % CHART_COLORS.length] }))} />
          )}
        />

     {materialTypes.map((type, index) => (
       <Bar key={type} dataKey={type} stackId="agingMaterialType" name={type} fill={MATERIAL_TYPE_COLORS[type] || CHART_COLORS[index % CHART_COLORS.length]} shape={renderMinHeightSegment} />
       ))}
        <Line type="monotone" dataKey="value" stroke="none" dot={false} activeDot={false} isAnimationActive={false} name="Total" legendType="none">
          <LabelList content={renderAgingTopValuesLabel} />
        </Line>
      </ComposedChart>
    </ResponsiveContainer>
  </ChartCardWrapper>
         <ChartCardWrapper 
    title={`Top ${topLimit} ${filters.plant === 'All' ? 'Plants' : 'Materials'} by ${topDirection === 'worst' ? 'Low' : 'High'} Valuation`}

  data={topMoneyStacked}
   othersRow={topMoneyOthersRow}
   stackedColumns={materialTypes}
    headerExtra={<TopWorstControls direction={topDirection} onDirectionChange={setTopDirection} limit={topLimit} onLimitChange={setTopLimit} maxSafeLimit={data?.topLimitMeta?.[0]?.maxSafeLimit} poolSize={data?.topLimitMeta?.[0]?.poolSize} />}
    categoryLabel={filters.plant === 'All' ? 'Plant' : 'Material'}
    dateLabel={dateFilterLabel(dateFilter)}
  >
    <div style={{ textAlign: 'center', fontSize: '0.9rem', color: '#9a3412', fontWeight: '700', marginBottom: '8px' }}>
      Total: ${formatYAxis(sumPieValues(data.topMoney))}
    </div>
   <RankedBarList data={topMoneyStacked} types={materialTypes} />
  </ChartCardWrapper>
      </div>
    </div>
  );
}

function BacklogDashboard() {
  const [filters, setFilters] = useState({ shippingRegion: 'All', plant: 'All', customer: 'All', product: 'All', shippingCountry: 'All' });
  const [options, setOptions] = useState({ regions: [], plants: [], customers: [], products: [], shippingCountries: [] });
  const [data, setData] = useState({ kpis: [], monthlyBacklog: [], agingBacklog: [], topCustomers: [], topPlants: [] });
  // Default changed from "current calendar year" to "rolling 12 months from
  // now" -- see filterBacklogMonthly's comment for why (past-elapsed months
  // were showing on load, which is what this whole change fixes).
  const [dateFilter, setDateFilter] = useState({ type: 'rolling' });
   const [custTopDirection, setCustTopDirection] = useState('top');
  const [custTopLimit, setCustTopLimit] = useState(5);
  const [plantTopDirection, setPlantTopDirection] = useState('top');
  const [plantTopLimit, setPlantTopLimit] = useState(5);

  // Same resolve-then-fetch sequencing as InventoryDashboard: fixes the same
  // race where e.g. picking a Customer while shippingRegion/shippingCountry
  // were still stale could momentarily send a self-contradictory filter combo
  // (matching zero rows) to the data endpoint before the resolver corrected it.
  useEffect(() => {
    const controller = new AbortController();
    const run = async () => {
      try {
        const res = await axios.get('http://localhost:8080/api/dashboard/backlog/filters', { params: filters, signal: controller.signal });
        setOptions(res.data);

        let newFilters = { ...filters };
        let hasChanges = false;

        if (res.data.resolvedRegion && res.data.resolvedRegion !== filters.shippingRegion) {
          newFilters.shippingRegion = res.data.resolvedRegion;
          hasChanges = true;
        }
        if (res.data.resolvedCountry && res.data.resolvedCountry !== filters.shippingCountry) {
          newFilters.shippingCountry = res.data.resolvedCountry;
          hasChanges = true;
        }

        if (filters.shippingCountry !== 'All' && !res.data.shippingCountries.includes(filters.shippingCountry)) {
          newFilters.shippingCountry = 'All';
          hasChanges = true;
        }
        if (filters.plant !== 'All' && !res.data.plants.includes(filters.plant)) {
          newFilters.plant = 'All';
          hasChanges = true;
        }
        if (filters.customer !== 'All' && !res.data.customers.includes(filters.customer)) {
          newFilters.customer = 'All';
          hasChanges = true;
        }
        if (filters.product !== 'All' && !res.data.products.includes(filters.product)) {
          newFilters.product = 'All';
          hasChanges = true;
        }

        if (hasChanges) {
          setFilters(newFilters);
          return; // don't fetch data with the stale combo -- effect re-runs with the corrected filters
        }

                               const dataRes = await axios.get('http://localhost:8080/api/dashboard/backlog', {
          params: {
            ...filters, custTopDirection, custTopLimit, plantTopDirection, plantTopLimit,
            dateType: dateFilter.type, dateYear: dateFilter.year, dateQuarter: dateFilter.quarter, dateMonth: dateFilter.month,
          },
          signal: controller.signal,
        });
        setData({ ...dataRes.data, monthlyBacklog: sortMonthly(dataRes.data.monthlyBacklog || []) });
      } catch (error) { if (!axios.isCancel(error)) console.error('Error fetching backlog dashboard:', error); }
    };
    run();
    return () => controller.abort();
   }, [filters.shippingRegion, filters.plant, filters.customer, filters.product, filters.shippingCountry, custTopDirection, custTopLimit, plantTopDirection, plantTopLimit, dateFilter]);

  // Two SEPARATE auto-correct effects -- Customers and Plants are
  // independent pools with independent caps (custMaxSafeLimit vs
  // plantMaxSafeLimit), so one effect must not drive both.
  useEffect(() => {
    const meta = data?.topLimitMeta?.[0];
    if (meta?.custMaxSafeLimit && custTopLimit > meta.custMaxSafeLimit) {
      setCustTopLimit(meta.custMaxSafeLimit);
    }
  }, [data?.topLimitMeta]);

  useEffect(() => {
    const meta = data?.topLimitMeta?.[0];
    if (meta?.plantMaxSafeLimit && plantTopLimit > meta.plantMaxSafeLimit) {
      setPlantTopLimit(meta.plantMaxSafeLimit);
    }
  }, [data?.topLimitMeta]);

  const availableMonths = useMemo(() => monthsByYear(data.monthlyBacklog), [data.monthlyBacklog]);
  // The current (in-progress) year is deliberately left OUT of the Year list.
  // Picking a full calendar year shows Jan-Dec of it -- for the current year
  // that means pulling already-elapsed months back in, which is exactly what
  // the rolling-12-months default exists to avoid. "Next 12 Months" already
  // covers the useful remainder of this year plus next; "All Years" is still
  // there as an escape hatch if someone genuinely wants the full history.
  // Any FULLY PAST year (not the in-progress one) stays available, since
  // there's no past/future straddling to worry about once a year has fully
  // ended. Computed from the real clock, not a hardcoded year, so this never
  // needs updating -- next year, this year becomes a normal past year again.
      const availableYears = useMemo(() => {
    const now = new Date();
    const currentYear = String(now.getFullYear());
    const nextYear = String(now.getFullYear() + 1);
    return [currentYear, nextYear].sort((a, b) => b - a);
  }, [availableMonths]);
  const filteredMonthly = useMemo(() => filterBacklogMonthly(data.monthlyBacklog, dateFilter), [data.monthlyBacklog, dateFilter]);

  const handleFilterChange = (e) => {
    const { name, value } = e.target;
    setFilters(prev => {
      const next = { ...prev, [name]: value };
      if (name === 'shippingRegion') {
         next.shippingCountry = 'All'; next.plant = 'All'; next.customer = 'All'; next.product = 'All';
      } else if (name === 'shippingCountry') {
         next.plant = 'All'; next.customer = 'All'; next.product = 'All';
      } else if (name === 'plant') {
         next.customer = 'All'; next.product = 'All';
      } else if (name === 'customer') {
         next.product = 'All';
      }
      return next;
    });
  };
  const handleResetFilters = () => {
    setFilters({ shippingRegion: 'All', plant: 'All', customer: 'All', product: 'All', shippingCountry: 'All' });
    setDateFilter({ type: 'rolling' });
  };

  // Replaces Total Open Backlog / Open Orders. pastDue + futureDue reconstructs
  // Replaces Total Open Backlog / Open Orders. pastDue + futureDue reconstructs
  // the old total exactly (nothing lost, just split), percentages computed
  // here so there's one source of truth for what "total" means.
  const pastDueUsd = data.kpis?.[0]?.past_due_usd || 0;
  const futureDueUsd = data.kpis?.[0]?.future_due_usd || 0;
  const pendingDueUsd = data.kpis?.[0]?.pending_due_usd || 0;
  const totalBacklogUsd = pastDueUsd + futureDueUsd + pendingDueUsd;
  const pastDuePct = totalBacklogUsd > 0 ? (pastDueUsd / totalBacklogUsd) * 100 : 0;
  const futureDuePct = totalBacklogUsd > 0 ? (futureDueUsd / totalBacklogUsd) * 100 : 0;
  const pendingDuePct = totalBacklogUsd > 0 ? (pendingDueUsd / totalBacklogUsd) * 100 : 0;

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: '24px' }}>
      <div style={styles.filterCard}>
        <div style={{ display: 'flex', gap: '24px', flex: 1, flexWrap: 'wrap' }}>
            <div style={styles.filterGroup}>
            <label style={styles.filterLabel}>Ship Region:</label>
            <select name="shippingRegion" value={filters.shippingRegion} onChange={handleFilterChange} style={styles.select}>
                <option value="All">All Regions</option>
                {options.regions && options.regions.map((reg) => <option key={reg} value={reg}>{reg}</option>)}
            </select>
            </div>
            <div style={styles.filterGroup}>
            <label style={styles.filterLabel}>Ship Country:</label>
            <select name="shippingCountry" value={filters.shippingCountry} onChange={handleFilterChange} style={styles.select}>
                <option value="All">All Countries</option>
                {options.shippingCountries && options.shippingCountries.map((ctry) => <option key={ctry} value={ctry}>{ctry}</option>)}
            </select>
            </div>
            <div style={styles.filterGroup}>
            <label style={styles.filterLabel}>Plant:</label>
            <select name="plant" value={filters.plant} onChange={handleFilterChange} style={styles.select}>
                <option value="All">All Plants</option>
                {options.plants && options.plants.map((plant) => <option key={plant} value={plant}>{plant}</option>)}
            </select>
            </div>
            <div style={styles.filterGroup}>
            <label style={styles.filterLabel}>Customer:</label>
            <select name="customer" value={filters.customer} onChange={handleFilterChange} style={styles.select}>
                <option value="All">All Customers</option>
                {options.customers && options.customers.map((cust) => <option key={cust} value={cust}>{cust}</option>)}
            </select>
            </div>
            <div style={styles.filterGroup}>
            <label style={styles.filterLabel}>Product:</label>
            <select name="product" value={filters.product} onChange={handleFilterChange} style={styles.select}>
                <option value="All">All Products</option>
                {options.products && options.products.map((prod) => <option key={prod} value={prod}>{prod}</option>)}
            </select>
            </div>
            <div style={styles.filterGroup}>
            <label style={styles.filterLabel}>Date:</label>
                        <DateFilterDropdown value={dateFilter} onChange={setDateFilter} availableMonths={availableMonths} availableYears={availableYears} rollingOption pastDueOption allowEmptyYears showAllYearsOption={false} />
            </div>
        </div>
        <button type="button" onClick={handleResetFilters} style={styles.iconToggleBtn} title="Reset all filters">
          <RefreshCw size={18} />
        </button>
      </div>

      <div style={styles.kpiContainer}>
        <div style={styles.kpiCard}>
          <div style={styles.kpiIconWrapper}><DollarSign size={24} color="#ea580c"/></div>
          <div>
            <div style={styles.kpiLabel}>Total Backlog</div>
            <div style={styles.kpiValue}>${formatYAxis(totalBacklogUsd)}</div>
          </div>
        </div>
        <div style={styles.kpiCardSmall}>
          <div style={styles.kpiLabelSmall}>Past Due</div>
          <div style={styles.kpiValueSmall}>{pastDuePct.toFixed(1)}%</div>
        </div>
        <div style={styles.kpiCardSmall}>
          <div style={styles.kpiLabelSmall}>Future Due</div>
          <div style={styles.kpiValueSmall}>{futureDuePct.toFixed(1)}%</div>
        </div>
        <div style={styles.kpiCardSmall}>
          <div style={styles.kpiLabelSmall}>Pending Due</div>
          <div style={styles.kpiValueSmall}>{pendingDuePct.toFixed(1)}%</div>
        </div>
      </div>

      <div style={styles.quadrantGrid}>
        <ChartCardWrapper title="Monthly Backlog Valuation" data={filteredMonthly} categoryLabel="Month" dateLabel={dateFilterLabel(dateFilter)}>
          <ResponsiveContainer width="100%" height={360}>
            <LineChart data={filteredMonthly} margin={{ top: 60, left: 10, bottom: 35, right: 20 }}>
  <CartesianGrid strokeDasharray="3 3" stroke="#fed7aa" />
  <XAxis dataKey="label" stroke="#9a3412" angle={-45} textAnchor="end" height={60} tickMargin={5} />
  <YAxis width={80} tickFormatter={formatYAxis} stroke="#9a3412" domain={[0, (dataMax) => Math.ceil(dataMax * 1.15)]} />
  <Tooltip formatter={formatYAxis} />
  <Legend verticalAlign="top" height={35} />
  <Line type="monotone" dataKey="value" stroke="#db2777" strokeWidth={3} name="Total USD">
      <LabelList dataKey="value" position="top" formatter={formatYAxis} fill="#9a3412" fontSize={13} fontWeight="bold" />
  </Line>
</LineChart>
          </ResponsiveContainer>
        </ChartCardWrapper>

        <ChartCardWrapper title="Aging Backlog Breakdown" data={sortByFixedOrder(data.agingBacklog, AGING_BACKLOG_ORDER)} categoryLabel="Aging Bucket" dateLabel={dateFilterLabel(dateFilter)}>
          <ResponsiveContainer width="100%" height={360}>
            <BarChart data={sortByFixedOrder(data.agingBacklog, AGING_BACKLOG_ORDER)} margin={{ top: 30, left: 10, bottom: 20, right: 20 }}>
              <CartesianGrid strokeDasharray="3 3" stroke="#fed7aa" />
              <XAxis dataKey="label" stroke="#9a3412" />
              <YAxis width={80} tickFormatter={formatYAxis} stroke="#9a3412" />
              <Tooltip formatter={formatYAxis} />
              <Legend
                content={() => (
                  <CategoryLegend items={sortByFixedOrder(data.agingBacklog, AGING_BACKLOG_ORDER).map((e) => ({ label: e.label, color: AGING_BACKLOG_COLORS[e.label] || '#9ca3af' }))} />
                )}
              />
              <Bar dataKey="value" name="Total USD">
                  {sortByFixedOrder(data.agingBacklog, AGING_BACKLOG_ORDER).map((entry, index) => (
                  <Cell key={`cell-${index}`} fill={AGING_BACKLOG_COLORS[entry.label] || '#9ca3af'} />
                  ))}
                  <LabelList dataKey="value" position="top" formatter={formatYAxis} fill="#9a3412" fontSize={13} fontWeight="bold" />
              </Bar>
            </BarChart>
          </ResponsiveContainer>
        </ChartCardWrapper>

        <ChartCardWrapper 
          title={`Top ${custTopLimit} ${filters.customer === 'All' ? 'Customers' : 'Products'} by ${custTopDirection === 'worst' ? 'Low' : 'High'} Value`}
          data={data.topCustomers}
          othersRow={data.topCustomersOthers?.[0] ? { label: 'Others', value: Number(data.topCustomersOthers[0].value) || 0 } : null}
                    headerExtra={<TopWorstControls direction={custTopDirection} onDirectionChange={setCustTopDirection} limit={custTopLimit} onLimitChange={setCustTopLimit} maxSafeLimit={data?.topLimitMeta?.[0]?.custMaxSafeLimit} poolSize={data?.topLimitMeta?.[0]?.custPoolSize} />}
          categoryLabel={filters.customer === 'All' ? 'Customer' : 'Product'}
          dateLabel={dateFilterLabel(dateFilter)}
        >
                   <div style={{ textAlign: 'center', fontSize: '0.9rem', color: '#9a3412', fontWeight: '700', marginBottom: '8px' }}>
            Total: ${formatYAxis(sumPieValues(data.topCustomers))}
          </div>
          <RankedBarList data={data.topCustomers} />
        </ChartCardWrapper>

                <ChartCardWrapper 
          title={`Top ${plantTopLimit} ${filters.plant === 'All' ? 'Plants' : 'Shipping Countries'} by ${plantTopDirection === 'worst' ? 'Low' : 'High'} Value`}
          data={data.topPlants}
          othersRow={data.topPlantsOthers?.[0] ? { label: 'Others', value: Number(data.topPlantsOthers[0].value) || 0 } : null}
                    headerExtra={<TopWorstControls direction={plantTopDirection} onDirectionChange={setPlantTopDirection} limit={plantTopLimit} onLimitChange={setPlantTopLimit} maxSafeLimit={data?.topLimitMeta?.[0]?.plantMaxSafeLimit} poolSize={data?.topLimitMeta?.[0]?.plantPoolSize} />}
          categoryLabel={filters.plant === 'All' ? 'Plant' : 'Shipping Country'}
          dateLabel={dateFilterLabel(dateFilter)}
        >
                    <div style={{ textAlign: 'center', fontSize: '0.9rem', color: '#9a3412', fontWeight: '700', marginBottom: '8px' }}>
            Total: ${formatYAxis(sumPieValues(data.topPlants))}
          </div>
          <RankedBarList data={data.topPlants} />
        </ChartCardWrapper>
      </div>
    </div>
  );
}

function CopilotChart({ chartType, rawData }) {
  if (!rawData || chartType === 'NONE') return null;

  let parsedData = [];
  try {
    parsedData = typeof rawData === 'string' ? JSON.parse(rawData) : rawData;
  } catch (e) { return null; }

  if (!Array.isArray(parsedData) || parsedData.length === 0) return null;

  const keys = Object.keys(parsedData[0]);
  
  if (keys.length < 2) {
    return (
      <div style={{ marginTop: '10px', fontSize: '0.85rem', color: '#c2410c', fontStyle: 'italic', padding: '8px', backgroundColor: '#fff7ed', borderRadius: '6px' }}>
        *Chart hidden: The generated SQL only returned one column. A chart requires both categories and values to render.*
      </div>
    );
  }

  const xKey = keys.find(k => typeof parsedData[0][k] === 'string') || keys[0];
  const yKey = keys.find(k => typeof parsedData[0][k] === 'number') || keys[1];

  const safeData = parsedData.map(item => ({
    ...item,
    [yKey]: Number(item[yKey]) || 0
  }));

  return (
    <div style={{ marginTop: '16px', backgroundColor: '#fffaf5', padding: '16px', borderRadius: '8px', border: '1px solid #fed7aa' }}>
      <ResponsiveContainer width="100%" height={260}>
        {chartType === 'LINE' ? (
          <LineChart data={safeData} margin={{ top: 20, right: 20, bottom: 20, left: 10 }}>
            <CartesianGrid strokeDasharray="3 3" stroke="#fed7aa" />
            <XAxis dataKey={xKey} stroke="#9a3412" angle={-45} textAnchor="end" height={90} tickMargin={5} interval={0} tick={{ fontSize: 11 }} />
            <YAxis stroke="#9a3412" tickFormatter={formatYAxis} />
            <Tooltip formatter={formatYAxis} />
            <Line type="monotone" dataKey={yKey} stroke="#ea580c" strokeWidth={3} />
          </LineChart>
        ) : chartType === 'PIE' ? (
          <PieChart margin={{ top: 10, bottom: 10, left: 10, right: 10 }}>
            <Pie data={safeData} dataKey={yKey} nameKey={xKey} cx="50%" cy="50%" outerRadius={85} label={({ value }) => formatYAxis(value)}>
              {safeData.map((_, index) => <Cell key={`cell-${index}`} fill={CHART_COLORS[index % CHART_COLORS.length]} />)}
            </Pie>
            <Tooltip formatter={formatYAxis} />
            <Legend verticalAlign="bottom" />
          </PieChart>
        ) : (
          <BarChart data={safeData} margin={{ top: 20, right: 20, bottom: 20, left: 10 }}>
            <CartesianGrid strokeDasharray="3 3" stroke="#fed7aa" />
            <XAxis dataKey={xKey} stroke="#9a3412" angle={-45} textAnchor="end" height={90} tickMargin={5} interval={0} tick={{ fontSize: 11 }} />
            <YAxis stroke="#9a3412" tickFormatter={formatYAxis} />
            <Tooltip formatter={formatYAxis} />
            <Bar dataKey={yKey} fill="#ea580c">
              <LabelList dataKey={yKey} position="top" formatter={formatYAxis} fill="#9a3412" fontSize={12} fontWeight="bold" />
            </Bar>
          </BarChart>
        )}
      </ResponsiveContainer>
    </div>
  );
}

function ChatMessageItem({ msg }) {
  const [showSql, setShowSql] = useState(false);

  return (
    <div style={msg.sender === 'user' ? styles.chatMessageRowUser : styles.chatMessageRowBot}>
      <div style={styles.chatMessageContent}>
        <div style={styles.chatAvatar}>
          {msg.sender === 'user' ? <User size={22} color="#fff" /> : <Bot size={22} color="#fff" />}
        </div>
        <div style={styles.chatText}>
          <p style={{ margin: 0, fontWeight: msg.sender === 'user' ? '500' : '400' }}>{msg.text}</p>

          {msg.sender === 'bot' && <CopilotChart chartType={msg.chartType} rawData={msg.rawData} />}

          {msg.sql && (
            <div style={{ marginTop: '12px' }}>
              <button 
                onClick={() => setShowSql(!showSql)} 
                style={{ backgroundColor: 'transparent', border: 'none', color: '#ea580c', cursor: 'pointer', fontSize: '0.85rem', fontWeight: '600', padding: 0 }}
              >
                {showSql ? 'Hide SQL Query ▲' : 'View SQL Query ▼'}
              </button>
              {showSql && (
                <div style={styles.sqlContainer}>
                  <span style={styles.sqlHeader}>Executed SQL:</span>
                  <code style={styles.sqlCode}>{msg.sql}</code>
                </div>
              )}
            </div>
          )}
        </div>
      </div>
    </div>
  );
}

function AICopilot() {
  const [messages, setMessages] = useState([]);
  const [inputQuery, setInputQuery] = useState('');
  const [loading, setLoading] = useState(false);
  const [selectedModel, setSelectedModel] = useState('qwen');

  const handleSend = async (e) => {
    e.preventDefault();
    if (!inputQuery.trim()) return;

    const userMessage = { sender: 'user', text: inputQuery };
    setMessages((prev) => [...prev, userMessage]);
    setInputQuery('');
    setLoading(true);

    try {
      const res = await axios.post('http://localhost:8080/api/chat', { 
        question: userMessage.text, 
        model: selectedModel 
      });
      const botMessage = { 
        sender: 'bot', 
        text: res.data.summary, 
        sql: res.data.generatedSql,
        chartType: res.data.chartType,
        rawData: res.data.rawData 
      };
      setMessages((prev) => [...prev, botMessage]);
    } catch (error) {
      console.error('Error contacting AI copilot:', error);
      setMessages((prev) => [...prev, { sender: 'bot', text: 'Sorry, an error occurred. Check connection.' }]);
    }
    setLoading(false);
  };

  return (
    <div style={styles.chatWrapper}>
      <div style={{ display: 'flex', justifyContent: 'flex-end', padding: '0 20px', marginBottom: '10px' }}>
        <div style={{ backgroundColor: '#ffffff', padding: '6px 12px', borderRadius: '20px', border: '1px solid #fed7aa', display: 'flex', alignItems: 'center', gap: '8px', boxShadow: '0 2px 4px rgba(0,0,0,0.05)' }}>
          <span style={{ fontSize: '0.85rem', color: '#9a3412', fontWeight: '600' }}>SQL Engine:</span>
          <select 
            value={selectedModel} 
            onChange={(e) => setSelectedModel(e.target.value)}
            style={{ border: 'none', outline: 'none', backgroundColor: 'transparent', color: '#431407', fontSize: '0.9rem', cursor: 'pointer' }}
          >
            <option value="qwen">Qwen 3B (Local)</option>
            <option value="groq">Qwen3 27B (Cloud API)</option>
          </select>
        </div>
      </div>

      <div style={styles.chatMessageArea}>
        {messages.length === 0 && (
          <div style={styles.chatWelcome}>
            <Bot size={48} color="#ea580c" style={{ marginBottom: '20px' }} />
            <h2 style={{ fontSize: '1.8rem', color: '#431407', margin: '0 0 10px 0' }}>How can I help you today?</h2>
            <p style={{ color: '#9a3412', fontSize: '1.1rem' }}>Ask your AI Copilot about inventory, backlog, or supply chain analytics.</p>
          </div>
        )}
        {messages.map((msg, index) => (
          <ChatMessageItem key={index} msg={msg} />
        ))}
        {loading && (
          <div style={styles.chatMessageRowBot}>
            <div style={styles.chatMessageContent}>
              <div style={styles.chatAvatar}><Bot size={22} color="#fff" /></div>
              <div style={styles.chatText}><p style={{ margin: 0, color: '#ea580c', fontStyle: 'italic' }}>Analyzing database & formatting visualization...</p></div>
            </div>
          </div>
        )}
      </div>
      <div style={styles.chatInputWrapper}>
        <form onSubmit={handleSend} style={styles.chatInputForm}>
          <input type="text" value={inputQuery} onChange={(e) => setInputQuery(e.target.value)} placeholder="Message Supply Chain AI..." style={styles.chatInputField} />
          <button type="submit" disabled={loading || !inputQuery.trim()} style={styles.chatSendBtn}><Send size={20} /></button>
        </form>
      </div>
    </div>
  );
}

export default function App() {
  const [activeTab, setActiveTab] = useState('inventory');
  return (
    <div style={styles.appContainer}>
      <header style={styles.navbar}>
        <div style={styles.navBrand}>SUPPLY CHAIN DASHBOARD</div>
        <div style={styles.navButtons}>
          <button onClick={() => setActiveTab('inventory')} style={activeTab === 'inventory' ? styles.navBtnActive : styles.navBtn}><Archive size={18} style={{ marginRight: '6px' }} />Inventory</button>
          <button onClick={() => setActiveTab('backlog')} style={activeTab === 'backlog' ? styles.navBtnActive : styles.navBtn}><LayoutDashboard size={18} style={{ marginRight: '6px' }} />Backlog</button>
          <button onClick={() => setActiveTab('copilot')} style={activeTab === 'copilot' ? styles.navBtnActive : styles.navBtn}><Bot size={18} style={{ marginRight: '6px' }} />AI Copilot</button>
        </div>
      </header>
      <main style={activeTab === 'copilot' ? styles.mainContentChat : styles.mainContent}>
        {/* All three stay mounted permanently instead of being conditionally
            rendered -- conditional rendering (the old `{activeTab === 'x' &&
            <X />}` pattern) unmounts whichever dashboard isn't active, and
            React throws away ALL of a component's internal state (every
            filter, the date dropdown, everything) the instant it unmounts.
            Coming back to that tab then mounted a brand-new instance from
            scratch, resetting everything. Each one is now wrapped in a div
            using `display: contents` when active (the wrapper itself takes
            no part in layout, so AICopilot's flex-based chat layout inside
            `mainContentChat` still works exactly as if it were main's direct
            child) or `display: none` when inactive (hidden from view AND
            layout, but still fully mounted underneath) -- so its state just
            sits there intact, waiting, until you switch back to it. */}
        <div style={{ display: activeTab === 'inventory' ? 'contents' : 'none' }}>
          <InventoryDashboard />
        </div>
        <div style={{ display: activeTab === 'backlog' ? 'contents' : 'none' }}>
          <BacklogDashboard />
        </div>
        <div style={{ display: activeTab === 'copilot' ? 'contents' : 'none' }}>
          <AICopilot />
        </div>
      </main>
    </div>
  );
}

const styles = {
  appContainer: { minHeight: '100vh', backgroundColor: '#fff7ed', fontFamily: '-apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif' },
  navbar: { backgroundColor: '#ea580c', color: '#ffffff', display: 'flex', justifyContent: 'space-between', alignItems: 'center', padding: '0 24px', height: '64px', boxShadow: '0 2px 8px rgba(234, 88, 12, 0.25)' },
  navBrand: { fontWeight: 'bold', fontSize: '1.25rem', letterSpacing: '0.05em' },
  navButtons: { display: 'flex', gap: '12px' },
  navBtn: { display: 'flex', alignItems: 'center', backgroundColor: 'transparent', color: '#ffedd5', border: 'none', padding: '8px 16px', borderRadius: '6px', cursor: 'pointer', fontSize: '0.95rem', fontWeight: '500', transition: 'background-color 0.2s' },
  navBtnActive: { display: 'flex', alignItems: 'center', backgroundColor: '#9a3412', color: '#ffffff', border: 'none', padding: '8px 16px', borderRadius: '6px', cursor: 'pointer', fontSize: '0.95rem', fontWeight: '600' },
  
  mainContent: { padding: '24px', maxWidth: '1600px', margin: '0 auto' },
  
  filterCard: { backgroundColor: '#ffffff', borderRadius: '10px', padding: '16px 24px', marginBottom: '24px', display: 'flex', flexWrap: 'wrap', gap: '24px', boxShadow: '0 1px 4px rgba(0,0,0,0.06)', borderLeft: '5px solid #ea580c', position: 'sticky', top: '0', zIndex: 15 },
  filterGroup: { display: 'flex', alignItems: 'center', gap: '8px' },
  filterLabel: { fontWeight: '600', color: '#9a3412', fontSize: '0.9rem' },
  select: { padding: '8px 12px', borderRadius: '6px', border: '1px solid #fdba74', outline: 'none', backgroundColor: '#fffaf5', color: '#431407', fontSize: '0.9rem' },

  dateDropdownPanel: { position: 'absolute', top: 'calc(100% + 4px)', left: 0, zIndex: 20, backgroundColor: '#ffffff', border: '1px solid #fed7aa', borderRadius: '8px', boxShadow: '0 8px 20px rgba(0,0,0,0.12)', minWidth: '160px', padding: '6px', maxHeight: '320px', overflowY: 'auto' },
  dateDropdownRow: { display: 'flex', alignItems: 'center', padding: '7px 10px', borderRadius: '5px', fontSize: '0.88rem', color: '#431407' },
  dateDropdownExpandBtn: { border: '1px solid #fed7aa', backgroundColor: '#fff7ed', color: '#ea580c', width: '20px', height: '20px', borderRadius: '4px', cursor: 'pointer', fontSize: '0.85rem', lineHeight: 1, display: 'flex', alignItems: 'center', justifyContent: 'center', padding: 0 },

  topToggleBtn: { border: '1px solid #fed7aa', padding: '5px 12px', borderRadius: '14px', cursor: 'pointer', fontSize: '0.8rem', fontWeight: '600' },
    topLimitSelect: { padding: '5px 8px', borderRadius: '6px', border: '1px solid #fdba74', outline: 'none', backgroundColor: '#fffaf5', color: '#431407', fontSize: '0.8rem', cursor: 'pointer' },

  rankedListContainer: { width: '100%', maxHeight: '380px', overflowY: 'auto', paddingRight: '4px' },
  rankedRow: { display: 'flex', alignItems: 'center', gap: '10px', padding: '8px 4px' },
  rankedLabel: { width: '150px', flexShrink: 0, fontSize: '0.85rem', color: '#431407', fontWeight: '600', whiteSpace: 'nowrap', overflow: 'hidden', textOverflow: 'ellipsis' },
  rankedBarTrack: { flex: 1, height: '16px', backgroundColor: '#fff7ed', borderRadius: '8px', overflow: 'hidden' },
  rankedBarFill: { height: '100%', borderRadius: '8px', transition: 'width 0.3s ease' },
  rankedValue: { width: '70px', flexShrink: 0, textAlign: 'right', fontSize: '0.85rem', fontWeight: '700', color: '#9a3412' },
  kpiContainer: { display: 'flex', gap: '24px', marginBottom: '24px', flexWrap: 'nowrap' },
  kpiCard: { flex: 1, backgroundColor: '#ffffff', borderRadius: '12px', padding: '24px', display: 'flex', alignItems: 'center', gap: '20px', boxShadow: '0 2px 8px rgba(0,0,0,0.06)', border: '1px solid #fed7aa' },
  kpiIconWrapper: { backgroundColor: '#fff7ed', padding: '16px', borderRadius: '50%' },
  kpiLabel: { fontSize: '0.95rem', color: '#9a3412', fontWeight: '600', marginBottom: '4px' },
  kpiValue: { fontSize: '1.8rem', color: '#431407', fontWeight: 'bold' },
  kpiSubValue: { fontSize: '0.85rem', color: '#9a3412', fontWeight: '600', marginTop: '4px' },
  kpiCardSmall: { flex: '0 0 140px', backgroundColor: '#ffffff', borderRadius: '12px', padding: '16px', display: 'flex', flexDirection: 'column', alignItems: 'center', justifyContent: 'center', boxShadow: '0 2px 8px rgba(0,0,0,0.06)', border: '1px solid #fed7aa' },
  kpiLabelSmall: { fontSize: '0.8rem', color: '#9a3412', fontWeight: '600', marginBottom: '4px', textAlign: 'center' },
  kpiValueSmall: { fontSize: '1.3rem', color: '#431407', fontWeight: 'bold' },

  quadrantGrid: { display: 'grid', gridTemplateColumns: 'repeat(2, 1fr)', gap: '24px' },
  chartCard: { backgroundColor: '#ffffff', borderRadius: '12px', padding: '24px', boxShadow: '0 2px 8px rgba(0,0,0,0.06)', border: '1px solid #fed7aa', display: 'flex', flexDirection: 'column', alignItems: 'center', position: 'relative' },
  chartHeader: { display: 'flex', justifyContent: 'space-between', alignItems: 'center', width: '100%', marginBottom: '20px' },
  chartTitle: { margin: 0, fontSize: '1.1rem', fontWeight: '600', color: '#9a3412' },
  chartDateBadge: { fontSize: '0.85rem', color: '#c2410c', fontWeight: '800', marginTop: '2px' },
  iconToggleBtn: { backgroundColor: '#fff7ed', border: '1px solid #fed7aa', color: '#ea580c', padding: '6px', borderRadius: '6px', cursor: 'pointer', display: 'flex', alignItems: 'center', justifyContent: 'center' },
  
  tableContainer: { width: '100%', height: '360px', overflowY: 'auto' },
  dataTable: { width: '100%', borderCollapse: 'collapse' },
  th: { padding: '12px', textAlign: 'left', backgroundColor: '#fffaf5', color: '#9a3412', fontWeight: '600', borderBottom: '2px solid #fed7aa', position: 'sticky', top: 0, zIndex: 1 },
   td: { padding: '12px', color: '#431407', fontSize: '0.95rem' },
  tableTotalRow: { borderTop: '2px solid #ea580c', backgroundColor: '#fffaf5' },
  tableTotalCell: { padding: '12px', color: '#431407', fontSize: '0.95rem', fontWeight: '700' },

  mainContentChat: { height: 'calc(100vh - 64px)', display: 'flex', flexDirection: 'column' },
  chatWrapper: { flex: 1, display: 'flex', flexDirection: 'column', position: 'relative' },
  chatMessageArea: { flex: 1, overflowY: 'auto', paddingBottom: '120px' },
  chatWelcome: { display: 'flex', flexDirection: 'column', alignItems: 'center', justifyContent: 'center', height: '80%', textAlign: 'center' },
  chatMessageRowUser: { padding: '30px 20px', display: 'flex', justifyContent: 'center', backgroundColor: 'transparent' },
  chatMessageRowBot: { padding: '30px 20px', display: 'flex', justifyContent: 'center', backgroundColor: '#ffffff', borderTop: '1px solid #ffedd5', borderBottom: '1px solid #ffedd5' },
  chatMessageContent: { width: '100%', maxWidth: '800px', display: 'flex', gap: '24px' },
  chatAvatar: { width: '38px', height: '38px', borderRadius: '10px', backgroundColor: '#ea580c', display: 'flex', alignItems: 'center', justifyContent: 'center', flexShrink: 0 },
  chatText: { flex: 1, fontSize: '1.05rem', lineHeight: '1.7', color: '#1e293b' },
  chatInputWrapper: { position: 'absolute', bottom: 0, left: 0, right: 0, padding: '24px 20px', background: 'linear-gradient(180deg, rgba(255,247,237,0) 0%, rgba(255,247,237,1) 25%)', display: 'flex', flexDirection: 'column', alignItems: 'center' },
  chatInputForm: { width: '100%', maxWidth: '800px', display: 'flex', gap: '12px', backgroundColor: '#ffffff', padding: '10px 14px', borderRadius: '32px', boxShadow: '0 8px 24px rgba(234, 88, 12, 0.15)', border: '1px solid #fed7aa' },
  chatInputField: { flex: 1, border: 'none', outline: 'none', padding: '12px 16px', fontSize: '1.05rem', backgroundColor: 'transparent', color: '#431407' },
  chatSendBtn: { backgroundColor: '#ea580c', color: '#ffffff', border: 'none', width: '46px', height: '46px', borderRadius: '50%', cursor: 'pointer', display: 'flex', alignItems: 'center', justifyContent: 'center', transition: 'opacity 0.2s' },
  sqlContainer: { marginTop: '16px', backgroundColor: '#0f172a', padding: '14px 18px', borderRadius: '8px', color: '#67e8f9' },
  sqlHeader: { display: 'block', color: '#94a3b8', fontSize: '0.8rem', marginBottom: '8px', fontWeight: '600' },
  sqlCode: { fontFamily: 'monospace', fontSize: '0.9rem', whiteSpace: 'pre-wrap', wordBreak: 'break-all' }
};