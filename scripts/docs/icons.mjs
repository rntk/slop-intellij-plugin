const paths = {
  branch: '<circle cx="6" cy="5" r="2"/><circle cx="6" cy="19" r="2"/><circle cx="18" cy="7" r="2"/><path d="M6 7v10M6 15c0-5 12-1 12-6"/>',
  code: '<path d="m8 6-6 6 6 6m8-12 6 6-6 6M14 4l-4 16"/>',
  summary: '<path d="M8 3H6a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V9a2 2 0 0 0-2-2h-4V3H8Zm6 0 5 5M8 12h8m-8 4h6"/>',
  folder: '<path d="M3 8V6a2 2 0 0 1 2-2h5l2 3h7a2 2 0 0 1 2 2v2M3 8v10a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2v-7H8m-1 5h4"/>',
  topics: '<path d="m3.5 10 7-7h6l4 4v6l-7 7a2 2 0 0 1-3 0l-7-7a2 2 0 0 1 0-3Z"/><circle cx="15.5" cy="8" r="1"/>',
  layers: '<path d="m12 3 9 5-9 5-9-5 9-5Zm-9 9 9 5 9-5m-18 4 9 5 9-5"/>',
  group: '<rect x="8" y="3" width="8" height="5" rx="1"/><rect x="2.5" y="16" width="7" height="5" rx="1"/><rect x="14.5" y="16" width="7" height="5" rx="1"/><path d="M12 8v4m-6 4v-4h12v4"/>',
  atom: '<ellipse cx="12" cy="12" rx="4" ry="10"/><ellipse cx="12" cy="12" rx="4" ry="10" transform="rotate(60 12 12)"/><ellipse cx="12" cy="12" rx="4" ry="10" transform="rotate(120 12 12)"/><circle cx="12" cy="12" r="1.1" fill="currentColor" stroke="none"/>',
  chart: '<path d="M3.5 4v15h17M8 15v-4m5 4V7m5 8v-6"/>',
  braces: '<path d="M9 4H7a2 2 0 0 0-2 2v3a3 3 0 0 1-3 3 3 3 0 0 1 3 3v3a2 2 0 0 0 2 2h2m6-16h2a2 2 0 0 1 2 2v3a3 3 0 0 0 3 3 3 3 0 0 0-3 3v3a2 2 0 0 1-2 2h-2"/>',
  heat: '<rect x="3.5" y="4" width="17" height="16" rx="2"/><path d="M8 8h2m4 0h2m-8 4h8m-8 4h5"/><path d="M14 12h2" stroke-width="3"/>',
  wall: '<rect x="3" y="3.5" width="8" height="10" rx="1.2"/><rect x="15" y="3.5" width="6" height="5" rx="1.2"/><rect x="15" y="12" width="6" height="8.5" rx="1.2"/><rect x="3" y="17" width="8" height="3.5" rx="1.2"/>',
  words: '<path d="M3 19 9 5l6 14m-10-4h8m5-7h3m-1.5 0v11"/>',
  metrics: '<path d="M3 19h18M4 15l5-5 4 2 7-7m-5 0h5v5"/><path d="M8 19v-2m4 2v-3m4 3v-4"/>',
  move: '<path d="M3 7h17m-4-4 4 4-4 4m5 6H4m4-4-4 4 4 4"/>',
  walk: '<circle cx="5" cy="18" r="2.4"/><circle cx="19" cy="6" r="2.4"/><path d="M7.5 18h5.3a3 3 0 1 0 0-6H10a3 3 0 0 1 0-6h6.5"/>',
  chat: '<path d="M20.5 11.5a8.6 8.6 0 0 1-8.5 8.5 9 9 0 0 1-3.1-.6L4 21l1.5-4.8a8.5 8.5 0 1 1 15-4.7Z"/><path d="M8.5 10.5h7m-7 3.5H13"/>',
  report: '<path d="M8 3H5a1 1 0 0 0-1 1v15a1 1 0 0 0 1 1h14a1 1 0 0 0 1-1v-3m0-7V4a1 1 0 0 0-1-1H8Zm0 5h5m-5 4h3m-3 4h3m4-3 4-4m-3 0h3v3"/>',
  canvas: '<rect x="3" y="3.5" width="8" height="6" rx="1"/><rect x="14" y="14.5" width="7" height="6" rx="1"/><path d="M7 10v5a2 2 0 0 0 2 2h5m-9-11h4m7 11h3"/>',
  terminal: '<rect x="3" y="4" width="18" height="16" rx="2"/><path d="m7 9 3 3-3 3m6 0h4"/>',
  cursor: '<path d="m5 4 15 9-7 1.5-3 6.5L5 4Z"/>',
  compass: '<circle cx="12" cy="12" r="9"/><path d="m15.5 8.5-2 5-5 2 2-5 5-2Z"/>',
  download: '<path d="M12 3v12m-5-5 5 5 5-5M4 16v3a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-3"/>',
  play: '<path d="M8 5a.7.7 0 0 1 1.1-.6l11 7a.7.7 0 0 1 0 1.2l-11 7A.7.7 0 0 1 8 19Z"/>',
  split: '<rect x="3" y="5" width="18" height="14" rx="2"/><path d="M12 5v14m-6-9h3m-3 4h3m6-4h3m-3 4h3"/>',
  outline: '<path d="M8 6h12M8 12h10M8 18h12M4 6h.01M4 12h.01M4 18h.01"/>',
  explorer: '<rect x="3" y="4" width="18" height="16" rx="2"/><path d="M3 8h18m-12 0v12m-3-9h.01M6 14h.01M6 17h.01m6-5h5m-5 4h4"/>',
  tree: '<circle cx="5" cy="5" r="1.5"/><circle cx="17.5" cy="11.5" r="1.5"/><circle cx="17.5" cy="19" r="1.5"/><path d="M5 6.5V19h11m-11-7.5h11"/>',
  radar: '<path d="m12 3 9 6.5-3.5 10h-11L3 9.5 12 3Zm0 0v9m9-2.5L12 12m5.5 7.5L12 12m-5.5 7.5L12 12m-9-2.5 9 2.5"/>',
  circle: '<circle cx="12" cy="12" r="9"/><circle cx="9.5" cy="12.5" r="4"/><circle cx="15.5" cy="10" r="2"/>',
  search: '<circle cx="10.5" cy="10.5" r="5.5"/><path d="m15 15 5 5"/>',
  sort: '<path d="M4 6h16M4 12h12m-12 6h8m5-1 2 2 2-2m-2-5v7"/>',
  chevron: '<path d="m9 6 6 6-6 6"/>',
  arrow: '<path d="M4 12h15m-6-6 6 6-6 6"/>',
  external: '<path d="M14 4h6v6m0-6-9 9m7-1v6a2 2 0 0 1-2 2H6a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h6"/>',
  expand: '<path d="M14 4h6v6m0-6-6 6M10 20H4v-6m0 6 6-6"/>',
  image: '<rect x="3" y="4" width="18" height="16" rx="2"/><circle cx="8.5" cy="9.5" r="1.5"/><path d="m4 18 5-5 3 3 4-5 5 6"/>',
  grid: '<rect x="3.5" y="3.5" width="6" height="6" rx="1"/><rect x="14.5" y="3.5" width="6" height="6" rx="1"/><rect x="3.5" y="14.5" width="6" height="6" rx="1"/><rect x="14.5" y="14.5" width="6" height="6" rx="1"/>',
  info: '<circle cx="12" cy="12" r="9"/><path d="M12 11v5m0-8h.01"/>',
  github: '<path fill="currentColor" stroke="none" d="M12 .9a11.2 11.2 0 0 0-3.54 21.82c.56.1.76-.24.76-.54l-.02-2.08c-3.11.67-3.76-1.32-3.76-1.32-.51-1.29-1.24-1.63-1.24-1.63-1.01-.7.08-.69.08-.69 1.12.08 1.71 1.15 1.71 1.15 1 1.71 2.6 1.22 3.24.93.1-.72.39-1.22.71-1.5-2.48-.28-5.09-1.24-5.09-5.53 0-1.22.44-2.22 1.15-3-.12-.28-.5-1.42.11-2.96 0 0 .94-.3 3.08 1.15A10.7 10.7 0 0 1 12 6.32c.95 0 1.9.13 2.8.38 2.14-1.45 3.08-1.15 3.08-1.15.61 1.54.23 2.68.11 2.96.72.78 1.15 1.78 1.15 3 0 4.3-2.61 5.24-5.1 5.52.4.35.76 1.03.76 2.07l-.01 3.08c0 .3.2.65.77.54A11.2 11.2 0 0 0 12 .9Z"/>',
};

export function icon(name, className = "") {
  const shape = paths[name];
  if (!shape) throw new Error(`Unknown icon: ${name}`);
  return `<svg${className ? ` class="${className}"` : ""} viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">${shape}</svg>`;
}

const viewIcons = {
  diff: "branch",
  code: "code",
  summaries: "summary",
  "file-tree": "folder",
  topics: "topics",
  "deep-topics": "layers",
  grouping: "group",
  atoms: "atom",
  charts: "chart",
  constructs: "braces",
  heatmap: "heat",
  "diffs-wall": "wall",
  "code-wall": "wall",
  words: "words",
  "code-words": "words",
  metrics: "metrics",
  moves: "move",
  walkthrough: "walk",
  chat: "chat",
  "report-viewer": "report",
  "canvas-sessions": "canvas",
  "api-logs": "terminal",
  install: "download",
  start: "compass",
  "context-picker": "cursor",
  "call-graphs": "group",
  tours: "play",
  "summaries-split": "split",
  "summaries-outline": "outline",
  "summaries-explorer": "explorer",
  "summaries-diff": "branch",
  "charts-circles": "circle",
  "charts-radar": "radar",
  "constructs-answers": "chat",
  "constructs-topics": "topics",
  "heatmap-code-match": "search",
  "words-diff-overview": "chart",
  "words-constructs": "braces",
  "code-words-constructs": "braces",
  "metrics-complexity": "chart",
  "moves-chart": "move",
};

// Layouts that several categories share, such as Topics and Grouping.
const layoutIcons = { hierarchy: "group", tree: "tree", radar: "radar", document: "summary" };

const iconTones = {
  branch: "blue", code: "blue", summary: "violet", folder: "ochre", topics: "teal",
  layers: "indigo", group: "blue", atom: "violet", chart: "teal", braces: "ochre",
  heat: "coral", wall: "indigo", words: "rose", metrics: "teal", move: "blue",
  walk: "ochre", chat: "violet", report: "blue", canvas: "indigo", terminal: "teal",
  download: "blue", compass: "teal", cursor: "violet", play: "coral", split: "indigo",
  outline: "violet", explorer: "blue", tree: "teal", radar: "indigo", circle: "ochre", search: "coral",
};

/** Icon name for a view: its own, its shared layout's, or its category's. */
export function viewIcon(slug, category) {
  const layout = category && slug.slice(category.length + 1);
  const name = viewIcons[slug] ?? layoutIcons[layout] ?? viewIcons[category];
  if (!name) throw new Error(`No icon for view: ${slug}`);
  return name;
}

export function viewGlyph(slug, category) {
  const name = viewIcon(slug, category);
  return `<span class="view-glyph tone-${iconTones[name]}">${icon(name)}</span>`;
}
