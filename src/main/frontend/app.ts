import { Cloud, List, LogOut, RefreshCw, Search, TriangleAlert, X } from 'lucide';
import { aboutButton } from './about';
import { api, ApiError } from './api';
import { Assistant } from './assistant/chat';
import { h, icon, replace } from './dom';
import { deletePolicy, PolicyEditor, type PolicyId } from './editor/editor';
import { type Match, narrow, search } from './filter';
import { type Crumb, FocusView, TYPE_LABEL } from './focus';
import { namespaceOf, podName, workloadOf } from './ids';
import { kindIcon, kindOf } from './icons';
import { LineTip } from './linetip';
import { IsoView } from './map/iso';
import type { SceneHandlers, SceneView } from './map/scene';
import { SpaceView } from './map/space';
import { doorOverview, type Floor, focusPlan, overviewPlan } from './map/plan';
import { MapView } from './map/view';
import { NamespaceView } from './nsview';
import { type FilterKey, matching, Outline } from './outline';
import { nameOf, Panel } from './panel';
import { mark, themeToggle } from './toggle';
import { byNamespace, namespaceId, onWays, type Trace, Tracer, traceOf } from './trace';
import type { Focus, Link, ListedPolicy, NamespaceDetail, Overview, SessionInfo } from './types';
import { LEVEL_ICON, LEVEL_NAME } from './ways';

const POLL_MS = 30_000;

/** Where the person is: an overview, or a trail of focused items on top of it. */
interface Place { trail: string[] }

let overview: Overview | null = null;
let signature = '';
let includeSystem = false;
/** Otherwise only namespaces are drawn, and one line stands for all connections between two of them. */
let showWorkloads = false;
/** Keeps the whole picture under a selection, faded, instead of drawing the selection on its own. */
let showUnrelated = false;
let filters = new Set<FilterKey>();
let trail: string[] = [];
let session: SessionInfo;
let loadedAt = 0;
let connectionProblem = '';
let focusRequest = 0;
/** What is chosen on the overviews: highlighted there and previewed in the panel. */
let selected: string | null = null;
/** What is typed in the search box, what it names, and the part of the cluster that is drawn. */
let query = '';
let matches: Match[] = [];
let shown: Overview | null = null;
/** The item whose own picture is drawn, or '' for the plan of everything. */
let pictured = '';
let chosen: Trace | null = null;
/** Boxes of many routes that have been opened. */
const opened = new Set<string>();
/** What the views draw. */
let floor: Floor | null = null;
/** The connections of each workload the search named, which the map's own lines do not show. */
let peers = new Map<string, string[]>();
let searches = 0;
/** With more workloads named than this, their namespaces' lines stand in for their own. */
const PRECISE = 8;
type Base = 'map' | 'iso' | 'space';
const BASES: Record<Base, { hash: string; name: string }> = {
  space: { hash: '#/', name: '3D' }, iso: { hash: '#/iso', name: 'Isometric' }, map: { hash: '#/map', name: 'Map' }
};
const baseOf = (hash: string): Base => hash === BASES.iso.hash ? 'iso' : hash === BASES.map.hash ? 'map' : 'space';
/** The overview the person is on: the layers, where it opens, the isometric view or the flat map. Focus opens on top. */
let base: Base = 'space';
let switches = 0;

const root = document.getElementById('app')!;
const where = h('span', { class: 'where' });
const updated = h('span', { class: 'updated', role: 'status' });
const banners = h('div', { class: 'banners' });
const outlineHost = h('aside', { class: 'outline', id: 'outline', 'aria-label': 'Outline' });
const canvasHost = h('div', { class: 'canvas-host' });
const focusHost = h('div', { class: 'focus-view', hidden: true });
const isoHost = h('div', { class: 'canvas-host', hidden: true });
const spaceHost = h('div', { class: 'canvas-host', hidden: true });
const note = h('div', { class: 'center-note', role: 'status' }, 'Reading the cluster…');
const toast = h('div', { class: 'toast', role: 'status', hidden: true });
const panelHost = h('aside', { class: 'panel', 'aria-label': 'Details' });
const body = h('div', { class: 'body' });
/** Says what is selected on an overview, and lets it go. */
const selectionNote = h('div', { class: 'selection', hidden: true });

function fail(error: unknown): void {
  if (error instanceof ApiError && error.status === 401) location.assign('/login?expired');
}

let toastTimer = 0;

function say(message: string): void {
  toast.textContent = message;
  toast.hidden = false;
  clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => {
    toast.hidden = true;
  }, 5000);
}

const editorHandlers = {
  applied: (message: string) => {
    say(message);
    // Whatever was read before the change is out of date.
    signature = '';
    void load(true);
  },
  fail,
  overview: () => overview,
  cluster: () => session.cluster
};
const editor = new PolicyEditor(editorHandlers);
const removePolicy = (id: PolicyId) => void deletePolicy(id, editorHandlers);
let assistant: Assistant | null = null;
/** The assistant is told what "this" would mean: what is focused, or else what is chosen. */
const context = () => assistant?.context(trail[trail.length - 1] ?? selected);
const panel = new Panel(panelHost, {
  open: id => open(id),
  details: id => go(workloadOf(id)),
  create: from => void editor.create(from),
  edit: policy => void editor.edit(policy),
  remove: removePolicy,
  fail
}, () => overview);
const focusView = new FocusView(focusHost, {
  focus: id => go(id),
  explain: (from, to) => void panel.explain(from, to),
  lineHover: (links, x, y) => lineHover(links, x, y),
  back: steps => history.go(-steps)
});
const namespaceView = new NamespaceView(focusHost, {
  focus: id => go(id),
  explain: (from, to) => void panel.explain(from, to),
  lineHover: (links, x, y) => lineHover(links, x, y),
  back: steps => history.go(-steps)
});
/** What stands on an overview for an item: with workloads hidden, its namespace. */
const onView = (id: string) => (showWorkloads || pictured ? id : namespaceId(id));
let traced: string | null = null;
let latest: Trace | null = null;

/** What the selected item is drawn with: what leads to it, what it talks to, and nothing else. */
function selectionPlan(trace: Trace, full: Overview): Floor | null {
  const viewport = map?.viewport() ?? { w: 900, h: 750 };
  const node = full.gateways.find(g => g.id === trace.id);
  if (node && (node.level === 'GATEWAY' || node.level === 'ENTRANCE')) {
    const own = doorOverview(full, node.id);
    const names = new Set(own.links.filter(l => l.from.startsWith('gw:') && /^(ns|w):/.test(l.to)).map(l => namespaceOf(l.to)));
    return overviewPlan(own, full.namespaces.filter(n => names.has(n.name)), viewport, showWorkloads);
  }
  return focusPlan(trace, full, full.namespaces, showWorkloads, opened);
}

function planned(): Floor | null {
  if (!overview || !shown) return null;
  if (pictured && chosen) return selectionPlan(chosen, overview);
  const namespaces = visibleNamespaces();
  return namespaces.length ? overviewPlan(shown, namespaces, map?.viewport() ?? { w: 900, h: 750 }, showWorkloads) : null;
}

/**
 * Lays the picture out again and hands it to the views.
 *
 * @param fit frame it whole
 * @param turn let what stays travel to its new place
 */
function redraw(fit: boolean, turn: boolean): void {
  floor = planned();
  map?.show(floor, fit, turn && base === 'map');
  map?.mark(found());
  for (const slot of slots) {
    slot.stale = true;
    slot.refit ||= fit;
    // Only what is on screen can be seen turning; the others are simply built when they are next shown.
    slot.turn = turn && base !== 'map' && slot === scenes[base];
  }
  if (base !== 'map' && !trail.length) openScene(scenes[base] as Slot);
  applyFilters();
}

/** Hands the connections of the selection, or of what is pointed at, to the view on screen. */
function present(trace: Trace | null): void {
  latest = trace;
  const mine = !!selected && trace?.id === workloadOf(selected);
  const wanted = mine && !showUnrelated && trace!.id !== 'internet' ? trace!.id : '';
  // A selection's picture stays while its connections are on the way.
  if (wanted || !selected || selected === 'internet' || showUnrelated) {
    if (wanted !== pictured || (wanted && chosen !== trace)) {
      const another = wanted !== pictured;
      pictured = wanted;
      chosen = wanted ? trace : null;
      redraw(another, true);
      markSelection(false);
    }
  }
  // Where the picture is the selection's own, everything in it belongs and nothing needs to stand back.
  const drawn = trace && !showWorkloads && !pictured ? byNamespace(trace) : trace;
  traced = drawn?.id ?? null;
  const dim = !pictured;
  if (base === 'map') map?.showTrace(drawn, dim);
  else scenes[base].view?.showTrace(drawn, dim);
}

/** A pod keeps its own mark where pods are drawn. */
function markSelection(reveal: boolean): void {
  const marked = selected && onView(selected);
  map?.select(marked, reveal && base === 'map');
  for (const slot of slots) slot.view?.select(marked, reveal && slot === (base !== 'map' && scenes[base]));
}

const tracer = new Tracer(present);
const lineTip = new LineTip(() => overview, () => traced);
const lineHover = (links: Link[] | null, x?: number, y?: number) => lineTip.show(links, x, y);
const detail = (name: string) => api<NamespaceDetail>(`/api/namespaces/${encodeURIComponent(name)}`);
const hover = (id: string | null) => tracer.hover(id && workloadOf(id));
const outline = new Outline(outlineHost, {
  hover: id => {
    if (!trail.length) hover(id);
  },
  focus: id => open(id),
  filter: chosen => {
    filters = chosen;
    applyFilters();
  },
  policy: policy => {
    body.classList.remove('show-outline');
    void panel.policy(policy);
  },
  create: () => {
    body.classList.remove('show-outline');
    // Filled in for whatever is chosen.
    const chosen = trail[trail.length - 1] ?? selected;
    void editor.create(chosen && /^(ns|w|p):/.test(chosen) ? workloadOf(chosen) : null);
  }
});
let map: MapView | null = null;

/** The two drawn in space. Each is rebuilt when next shown rather than on every change. */
interface Slot<V extends SceneView = SceneView> {
  view: V | null;
  host: HTMLElement;
  stale: boolean;
  /** Framed afresh when it is next drawn. */
  refit: boolean;
  /** What stays travels to its new place when it is next drawn. */
  turn: boolean;
  create(handlers: SceneHandlers): V;
}

const isoSlot: Slot<IsoView> = {
  view: null, host: isoHost, stale: true, refit: false, turn: false,
  create: handlers => new IsoView(isoHost, handlers)
};
const spaceSlot: Slot<SpaceView> = {
  view: null, host: spaceHost, stale: true, refit: false, turn: false,
  create: handlers => new SpaceView(spaceHost, handlers)
};
const scenes = { iso: isoSlot, space: spaceSlot };
const slots = [isoSlot, spaceSlot] as Slot[];

// ---- selection ---------------------------------------------------------------------------

function select(id: string | null, reveal = false): void {
  // A box of many routes opens rather than being chosen.
  if (id?.startsWith('group:')) {
    opened.add(id);
    redraw(false, true);
    return;
  }
  selected = id;
  lineTip.hide();
  pinTrace();
  // What was being pointed at needs no new lines when it is selected.
  if (id && latest?.id === workloadOf(id)) present(latest);
  markSelection(reveal);
  showSelection();
  context();
}

/**
 * The selection stays lit until it is let go, wherever the pointer goes; failing a selection, the one
 * thing the search found, until something else is pointed at.
 */
function pinTrace(): void {
  const only = query && matches.length === 1 ? matches[0]!.id : null;
  const id = selected ?? only;
  tracer.pin(id && workloadOf(id), !!selected);
}

/** What the selection is, in words. */
function described(id: string): { symbol: Node; name: string; kind: string } {
  if (id === 'internet') return { symbol: icon(Cloud), name: 'Outside', kind: 'Everything outside the cluster' };
  if (id.startsWith('gw:')) {
    const node = overview?.gateways.find(g => g.id === id);
    return {
      symbol: icon(node ? LEVEL_ICON[node.level] : LEVEL_ICON.GATEWAY), name: nameOf(id, overview),
      kind: !node ? 'Way in' : node.level === 'SERVICE' ? `Service in ${node.namespace}`
        : node.level === 'ENTRANCE' ? `${LEVEL_NAME.ENTRANCE}, ${node.kind}` : node.kind
    };
  }
  if (id.startsWith('ns:')) return { symbol: kindIcon('Namespace', false), name: id.slice(3), kind: 'Namespace' };
  if (id.startsWith('p:')) return { symbol: kindIcon('Pod', false), name: podName(id), kind: `Pod in ${namespaceOf(id)}` };
  return { symbol: kindIcon(kindOf(id), false), name: nameOf(id, overview), kind: `${kindOf(id)} in ${namespaceOf(id)}` };
}

function showSelectionNote(): void {
  selectionNote.hidden = !selected || trail.length > 0;
  if (!selected) return;
  const { symbol, name, kind } = described(selected);
  replace(selectionNote,
    h('span', { class: 'muted' }, 'Selected'),
    h('span', { class: 'name', role: 'status' }, symbol, name),
    h('span', { class: 'muted kind' }, kind),
    h('button', { type: 'button', class: 'icon-button', 'aria-label': `Deselect ${name}`, title: 'Deselect (Esc)', onclick: () => select(null) },
      icon(X)));
}

/** The panel and outline say what is chosen, while an overview is on screen. */
function showSelection(): void {
  showSelectionNote();
  if (trail.length) return;
  outline.select(selected ?? '');
  if (selected) void panel.preview(selected);
  else if (overview) panel.summary(visibleNamespaces());
}

/** From the outline, search and panel: choose on an overview, move the focus inside focus. */
function open(id: string): void {
  body.classList.remove('show-outline');
  if (trail.length) go(workloadOf(id));
  else select(id, true);
}

// ---- navigation --------------------------------------------------------------------------

const hashOf = (place: Place) => place.trail.length ? `#/focus/${encodeURIComponent(place.trail[place.trail.length - 1]!)}` : BASES[base].hash;

function go(id: string): void {
  if (trail[trail.length - 1] === id) return;
  visit({ trail: [...trail, id] });
}

function visit(place: Place): void {
  history.pushState(place, '', hashOf(place));
  void arrive(place);
}

/** Shows one of the overviews, keeping the camera of each. */
function showBase(next: Base): void {
  const from = base;
  if (trail.length) {
    base = next;
    visit({ trail: [] });
    return;
  }
  if (from === next) return;
  lineTip.hide();
  const turn = ++switches;
  const settle = () => {
    if (turn !== switches) return;
    tracer.reset();
    base = next;
    history.replaceState(history.state, '', BASES[base].hash);
    drawViews();
    enterScene();
    select(selected);
  };
  // Leaving the layers for the flat map lays them down first.
  if (from === 'space' && next === 'map' && spaceSlot.view) spaceSlot.view.leave(settle);
  else settle();
}

/** Which of the views is on screen, and which tab says so. */
function drawViews(): void {
  // Focus opens on top of a view, whose tab stays chosen and leads back to it.
  const focused = trail.length > 0;
  mapTab.setAttribute('aria-pressed', String(base === 'map'));
  isoTab.setAttribute('aria-pressed', String(base === 'iso'));
  spaceTab.setAttribute('aria-pressed', String(base === 'space'));
  canvasHost.hidden = focused || base !== 'map';
  isoHost.hidden = focused || base !== 'iso';
  spaceHost.hidden = focused || base !== 'space';
  focusHost.hidden = !focused;
  // What there is to say about an empty picture or the selection, and what is drawn, belong on the
  // picture that is showing.
  if (!focused) (base === 'map' ? canvasHost : scenes[base].host).append(note, selectionNote, options);
  showSelectionNote();
}

/** Brings the view in space that is on screen up to date and shows it. */
function enterScene(): void {
  if (base === 'map') return;
  openScene(scenes[base] as Slot);
  scenes[base].view?.enter();
}

/** Builds a view if it is out of date. */
function openScene(slot: Slot): void {
  if (!shown) return;
  if (!slot.view) {
    try {
      slot.view = slot.create({ select: id => select(id), hover, detail, lineHover, explain: links => panel.connections(links) });
    } catch {
      replace(slot.host, h('div', { class: 'center-note' }, h('h2', {}, 'This view cannot be drawn'),
        h('p', {}, 'This browser does not offer WebGL.')));
      return;
    }
    slot.host.append(legend());
  }
  if (slot.stale) {
    slot.view.show(floor, slot.refit, slot.turn);
    slot.stale = slot.refit = slot.turn = false;
    applyFilters();
    slot.view.mark(found());
    slot.view.select(selected && onView(selected));
  }
}

async function arrive(place: Place): Promise<void> {
  const previous = trail[trail.length - 1] ?? null;
  trail = place.trail;
  const id = trail[trail.length - 1];
  context();
  const request = ++focusRequest;
  tracer.reset();
  lineTip.hide();
  namespaceView.close();
  drawViews();

  if (!id) {
    history.replaceState(history.state, '', hashOf(place));
    map?.remember(previous && onView(previous));
    enterScene();
    if (overview) select(selected);
    return;
  }
  outline.select(id);
  const crumbs = (): Crumb[] => trail.map(t => ({ id: t, name: nameOf(t, overview) }));
  focusView.message('Working out who can reach what…', crumbs(), BASES[base].name);
  try {
    const [focus, inside] = await Promise.all([
      api<Focus>(`/api/focus?id=${encodeURIComponent(id)}`),
      id.startsWith('ns:') ? detail(id.slice(3)) : null
    ]);
    if (request !== focusRequest) return;
    if (inside && overview) namespaceView.show(focus, inside, overview, crumbs(), BASES[base].name);
    else focusView.show(focus, overview, crumbs(), BASES[base].name);
    filterFocus();
    panel.details(focus, { pod: selected?.startsWith('p:') && workloadOf(selected) === focus.id ? selected : null });
    document.title = focus.type === 'gateway' ? `${focus.name} · Napoli` : `${focus.name} (${TYPE_LABEL[focus.type].toLowerCase()}) · Napoli`;
  } catch (error) {
    fail(error);
    if (request === focusRequest) focusView.message((error as Error).message, crumbs(), BASES[base].name);
  }
}

/** The place an address names, for links that are typed or pasted rather than followed. */
function placeInAddress(): Place {
  const wanted = /^#\/focus\/(.+)$/.exec(location.hash)?.[1];
  if (!wanted) base = baseOf(location.hash);
  return { trail: wanted ? [decodeURIComponent(wanted)] : [] };
}

window.addEventListener('popstate', event => {
  document.title = 'Napoli';
  let place = event.state as Place | null;
  if (!place) {
    place = placeInAddress();
    history.replaceState(place, '');
  }
  void arrive(place);
});

// ---- data --------------------------------------------------------------------------------

function visibleNamespaces() {
  return (shown?.namespaces ?? []).filter(n => includeSystem || !!query || !n.system);
}

function filterFocus(): void {
  namespaceView.filter(query);
  focusView.filter(query);
}

/** Every view follows the search box. */
async function searched(text: string): Promise<void> {
  query = text;
  matches = overview && query ? search(overview, query) : [];
  // Typing something else moves on from what was chosen.
  if (query && selected && !matches.some(m => workloadOf(m.id) === workloadOf(selected!))) select(null);
  const request = ++searches;
  await findPeers();
  if (request !== searches) return;
  drawMap(true);
  filterFocus();
}

/** Asks what each named workload connects to, when there are few enough of them. */
async function findPeers(): Promise<void> {
  const named = [...new Set(matches.filter(m => /^[wp]:/.test(m.id)).map(m => workloadOf(m.id)))];
  if (named.length > PRECISE) {
    peers = new Map();
    return;
  }
  const found = await Promise.all(named.map(async id => {
    try {
      const trace = traceOf(await api<Focus>(`/api/focus?id=${encodeURIComponent(id)}`));
      const found: [string, string[]] = [id, [...trace.peers.keys(), ...onWays(trace)]];
      return found;
    } catch {
      return null; // Its namespace's lines are used instead.
    }
  }));
  peers = new Map(found.filter(f => f !== null));
}

function applyFilters(): void {
  const chosen = filters.size ? new Set(matching(visibleNamespaces(), filters).map(n => n.name)) : null;
  map?.highlight(chosen);
  for (const slot of slots) slot.view?.highlight(chosen);
}

/** The items the search named, as far as they are drawn. */
function found(): Set<string> {
  return new Set(matches.map(m => onView(m.id)));
}

function drawMap(fit: boolean): void {
  if (!overview) return;
  matches = query ? search(overview, query) : [];
  shown = query ? narrow(overview, matches, includeSystem, peers) : overview;
  outline.search(query ? matches : null, query);
  const namespaces = visibleNamespaces();
  note.hidden = namespaces.length > 0;
  if (namespaces.length === 0) {
    replace(note, h('h2', {}, query ? 'Nothing matches' : 'No namespaces to show'),
      h('p', {}, query
        ? 'Nothing has that in its name. Press Escape to clear the search.'
          + (outline.policyHits(query) ? ' Policies with that name are listed at the bottom left.' : '')
        : overview.namespaces.length
          ? 'Only system namespaces are here. Turn on “Show system namespaces” at the top right to see them.'
          : 'Your account cannot see any namespace in this cluster. Sign out and name your namespaces on the sign-in page.'));
  }
  tracer.reset();
  lineTip.reset();
  // On narrow screens the panel lies under the map and decides its height, so it is filled first.
  if (!trail.length && !selected) panel.summary(namespaces);
  if (!selected) pictured = '';
  redraw(fit, false);
  if (selected) select(selected);
  else pinTrace();
}

function drawBanners(): void {
  const banner = (text: string, severe = false) =>
    h('div', { class: severe ? 'banner severe' : 'banner', role: severe ? 'alert' : 'status' }, icon(TriangleAlert), h('span', {}, text));
  const cluster = overview?.cluster;
  replace(banners,
    !!connectionProblem && banner(`${connectionProblem} The map shows what was last read.`, true),
    cluster?.enforcement === 'NOT_ENFORCED' && banner(
      `This cluster's network plugin (${cluster.cni}) does not enforce network policies. The map shows what the policies say, not what is actually blocked.`, true),
    cluster?.enforcement === 'UNKNOWN' && banner('Napoli could not tell whether this cluster enforces network policies.'),
    cluster?.restricted && banner('You can see only some namespaces, so connections from the others are missing.'),
    cluster?.warnings.map(w => banner(w)));
}

function showAge(): void {
  if (!loadedAt) return;
  const seconds = Math.round((Date.now() - loadedAt) / 1000);
  updated.textContent = seconds < 10 ? 'Updated just now' : seconds < 90 ? `Updated ${seconds} s ago` : `Updated ${Math.round(seconds / 60)} min ago`;
}

let loading = false;
/** A read was asked for while another was running, which may not include it. */
let again = false;

async function load(refresh = false): Promise<void> {
  if (loading) {
    again ||= refresh;
    return;
  }
  loading = true;
  try {
    const next = await api<Overview>(`/api/map${refresh ? '?refresh=true' : ''}`);
    loadedAt = Date.now();
    connectionProblem = '';
    const nextSignature = JSON.stringify({ ...next, cluster: { ...next.cluster, takenAt: '' } });
    const first = overview === null;
    overview = next;
    if (refresh || nextSignature !== signature) tracer.forget();
    replace(where, h('strong', {}, session.cluster), next.cluster.cni.toLowerCase() !== 'unknown' && `  ${next.cluster.cni}`);
    showAge();
    // A change to a policy need not change any connection, so the list is read every time.
    void api<ListedPolicy[]>('/api/policies').then(list => outline.setPolicies(list)).catch(fail);
    // Banners take room from the map, so they go up before the map measures itself.
    drawBanners();
    if (nextSignature !== signature) {
      signature = nextSignature;
      if (query) {
        matches = search(next, query);
        await findPeers();
      }
      outline.update(next);
      drawMap(first);
      if (first && !trail.length) enterScene();
      // What was open may have changed with the cluster.
      if (!first && trail.length) void arrive({ trail });
    }
  } catch (error) {
    fail(error);
    connectionProblem = (error as Error).message;
    if (!overview) {
      replace(note, h('h2', {}, 'The cluster could not be read'), h('p', {}, connectionProblem),
        h('button', { type: 'button', class: 'button primary', onclick: () => void load(true) }, 'Try again'));
    }
  } finally {
    loading = false;
    drawBanners();
    if (again) {
      again = false;
      signature = '';
      void load(true);
    }
  }
}

// ---- shell -------------------------------------------------------------------------------

const mapTab = h('button', { type: 'button', 'aria-pressed': 'true', onclick: () => showBase('map') }, 'Map');
const isoTab = h('button', { type: 'button', 'aria-pressed': 'false', title: 'The floor plan at an angle', onclick: () => showBase('iso') }, 'Isometric');
const spaceTab = h('button', { type: 'button', 'aria-pressed': 'false', title: 'The cluster in layers', onclick: () => showBase('space') }, '3D');
function searchBox(): HTMLElement {
  const input = h('input', {
    type: 'search', placeholder: 'Filter by name', 'aria-label': 'Filter by namespace, workload, pod, gateway or host name',
    autocomplete: 'off'
  });
  const count = h('span', { class: 'count', role: 'status' });
  let timer = 0;
  const apply = () => {
    clearTimeout(timer);
    const text = input.value.trim().toLowerCase();
    const done = text !== query ? searched(text) : Promise.resolve();
    const found = matches.length;
    const policies = outline.policyHits(query);
    count.textContent = !query ? '' : found > 0 ? `${found} ${found === 1 ? 'match' : 'matches'}`
      : policies > 0 ? `${policies} ${policies === 1 ? 'policy' : 'policies'}` : 'No match';
    return done;
  };
  input.addEventListener('input', () => {
    clearTimeout(timer);
    // The map is laid out again for each query, so wait for a pause in typing.
    timer = window.setTimeout(() => void apply(), 180);
  });
  input.addEventListener('keydown', event => {
    if (event.key === 'Escape') {
      input.value = '';
      void apply();
    } else if (event.key === 'Enter') {
      // The view is narrowed first, so that the chosen item is there to be shown.
      void apply().then(() => {
        if (matches[0]) open(matches[0].id);
      });
    }
  });
  return h('div', { class: 'search' }, icon(Search), input, count);
}

/** What is drawn, chosen in the top right corner of the picture. */
function viewOptions(): HTMLDetailsElement {
  const option = (label: string, title: string, change: (checked: boolean) => void) => {
    const box = h('input', { type: 'checkbox' });
    box.addEventListener('change', () => change(box.checked));
    return h('label', { class: 'check', title }, box, label);
  };
  const panel = h('details', { class: 'view-options' },
    h('summary', {}, 'View options'),
    h('div', { role: 'group', 'aria-label': 'What is drawn' },
      option('Show system namespaces', 'Draw kube-system, openshift-* and the like too', checked => {
        includeSystem = checked;
        outline.system(checked);
        drawMap(true);
      }),
      option('Show workloads', 'Draw what is in each namespace, with a line for each connection', checked => {
        showWorkloads = checked;
        drawMap(true);
      }),
      option('Show unrelated workloads', 'Keep the whole picture under a selection, with the rest faded', checked => {
        showUnrelated = checked;
        present(latest);
      })));
  // A narrow screen has no room for it to stand open.
  const narrow = window.matchMedia('(max-width: 900px)');
  const fold = () => {
    panel.open = !narrow.matches;
  };
  narrow.addEventListener('change', fold);
  fold();
  return panel;
}

const options = viewOptions();

function legend(): HTMLElement {
  const NS = 'http://www.w3.org/2000/svg';
  const line = (cls: string, width: number, dash = '') => {
    const svg = document.createElementNS(NS, 'svg');
    svg.setAttribute('viewBox', '0 0 26 10');
    svg.setAttribute('class', cls);
    svg.setAttribute('aria-hidden', 'true');
    const path = document.createElementNS(NS, 'path');
    path.setAttribute('d', 'M0 5H26');
    path.setAttribute('stroke', 'currentColor');
    path.setAttribute('stroke-width', String(width));
    if (dash) path.setAttribute('stroke-dasharray', dash);
    svg.append(path);
    return svg;
  };
  const key = h('div', { class: 'legend', 'aria-label': 'Legend' },
    h('span', {}, line('state-allowed', 2.5), 'Allowed'),
    h('span', {}, line('state-limited', 2.5, '8 5'), 'Limited'),
    h('span', {}, line('state-unknown', 2.5, '2 4'), 'Unknown'),
    h('span', {}, line('', 6), 'All workloads restricted'),
    h('span', {}, line('', 3), 'Some restricted'),
    h('span', {}, line('muted', 1.5, '6 4'), 'Unprotected'));
  // The hint stands above the legend, which takes a second row when the picture is not wide.
  new ResizeObserver(() => key.parentElement?.style.setProperty('--legend', `${key.offsetHeight}px`)).observe(key);
  return key;
}

async function start(): Promise<void> {
  try {
    session = await api<SessionInfo>('/api/session');
  } catch (error) {
    if (error instanceof ApiError && error.status !== 401) {
      replace(root, h('p', { class: 'error', role: 'alert' }, error.message));
      return;
    }
    location.assign('/login');
    return;
  }

  const signOut = async () => {
    await api('/api/session', { method: 'DELETE' }).catch(() => undefined);
    location.assign('/login');
  };
  const topbar = h('header', { class: 'topbar' },
    h('button', {
      type: 'button', class: 'icon-button outline-toggle', 'aria-label': 'Show the outline', 'aria-controls': 'outline',
      onclick: () => body.classList.toggle('show-outline')
    }, icon(List)),
    h('div', { class: 'brand' }, mark(), h('span', {}, 'Napoli')),
    where,
    h('div', { class: 'spacer' }),
    searchBox(),
    h('div', { class: 'segmented', role: 'group', 'aria-label': 'View' }, spaceTab, isoTab, mapTab),
    h('div', { class: 'spacer' }),
    updated,
    h('button', { type: 'button', class: 'icon-button', 'aria-label': 'Read the cluster again', title: 'Read the cluster again', onclick: () => void load(true) }, icon(RefreshCw)),
    themeToggle(),
    aboutButton(),
    h('span', { class: 'who', title: session.username }, session.username),
    h('button', { type: 'button', class: 'icon-button', 'aria-label': 'Sign out', title: 'Sign out', onclick: () => void signOut() }, icon(LogOut)));

  window.addEventListener('keydown', event => {
    // Escape means nothing to a checkbox, so it lets go of the selection from there too.
    const typing = (event.target as HTMLElement).closest('input:not([type="checkbox"]), textarea, select');
    if (event.key === 'Escape' && !typing && !trail.length && selected && !document.querySelector('dialog[open]')) select(null);
  });
  replace(body, outlineHost, h('main', { class: 'stage' }, banners, canvasHost, isoHost, spaceHost, focusHost), panelHost);
  replace(root, topbar, body);
  document.body.append(toast);
  assistant = new Assistant({
    overview: () => overview,
    cluster: () => session.cluster,
    applied: editorHandlers.applied,
    fail,
    openInEditor: p => void editor.draft(p.yaml, p.create, p),
    nameOf: id => nameOf(id, overview)
  });
  context();

  try {
    map = new MapView(canvasHost, {
      select: id => select(id),
      explain: links => panel.connections(links),
      hover,
      lineHover,
      detail
    });
    canvasHost.append(legend());
  } catch {
    replace(canvasHost, h('div', { class: 'center-note' }, h('h2', {}, 'The map cannot be drawn'),
      h('p', {}, 'This browser does not offer WebGL. The outline and the focus view still work.')));
  }

  // A reload or a shared address opens the same item again.
  const wanted = /^#\/focus\/(.+)$/.exec(location.hash)?.[1];
  base = baseOf(location.hash);
  history.replaceState({ trail: [] } satisfies Place, '', BASES[base].hash);
  // The view is on screen before the cluster is read, so that it can size itself and say it is reading.
  drawViews();
  await load();
  if (wanted && overview) go(decodeURIComponent(wanted));
  setInterval(() => {
    if (document.visibilityState === 'visible') void load();
  }, POLL_MS);
  setInterval(showAge, 5000);
}

void start();
