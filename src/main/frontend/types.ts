export type State = 'ALLOWED' | 'LIMITED' | 'BLOCKED' | 'UNKNOWN';
export type Walls = 'NONE' | 'SOME' | 'ALL';

export interface ClusterInfo {
  cni: string;
  enforcement: 'ENFORCED' | 'NOT_ENFORCED' | 'UNKNOWN';
  takenAt: string;
  warnings: string[];
  restricted: boolean;
}

export interface WorkloadName { id: string; kind: string; name: string; pods: string[] }

export interface NamespaceSummary {
  name: string;
  workloads: WorkloadName[];
  pods: number;
  ingress: Walls;
  egress: Walls;
  internetOut: State;
  internetIn: State | null;
  system: boolean;
  incomplete: boolean;
  /** Every Service of the namespace, whether or not anything leads to it from outside. */
  services: ServiceName[];
}

export interface ServiceName { id: string; name: string; targets: string[] }

/** How far along the way in from outside an object stands. */
export type Level = 'ENTRANCE' | 'GATEWAY' | 'ROUTE' | 'SERVICE';

/** One object on a way in from outside the cluster. */
export interface Gateway {
  id: string;
  level: Level;
  kind: string;
  name: string;
  /** Empty for what belongs to no namespace, such as an IngressClass. */
  namespace: string;
  hosts: string[];
  addresses: string[];
  tags: string[];
  details: string[];
  targets: string[];
  /** How many gateways stand before this one, for a gateway and its routes. */
  tier: number;
}

/** One way in, from "internet" (absent when there is none) to what it ends at. */
export interface Way { nodes: string[]; state: State }
export interface Link { from: string; to: string; state: State; ports: string }

export interface Overview {
  cluster: ClusterInfo;
  namespaces: NamespaceSummary[];
  gateways: Gateway[];
  links: Link[];
}

export interface PolicyRef { kind: string; namespace: string; name: string; label: string }
export interface PodInfo { name: string; ready: boolean; ips: string[] }

export interface Workload {
  id: string;
  kind: string;
  name: string;
  pods: PodInfo[];
  ports: string[];
  ingressRestricted: boolean;
  egressRestricted: boolean;
  internetOut: State;
  internetIn: State | null;
  policies: PolicyRef[];
}

export interface ServiceInfo { name: string; type: string; ports: string[]; workloads: string[] }

export interface NamespaceDetail {
  name: string;
  workloads: Workload[];
  services: ServiceInfo[];
  links: Link[];
  external: Link[];
  policies: PolicyRef[];
}

export interface Neighbour {
  id: string;
  type: 'workload' | 'namespace' | 'gateway' | 'internet';
  name: string;
  namespace: string;
  state: State;
  visible: State | null;
  ports: string;
}

export interface Focus {
  id: string;
  type: 'workload' | 'namespace' | 'gateway' | 'internet';
  name: string;
  namespace: string;
  inbound: Neighbour[];
  outbound: Neighbour[];
  policies: PolicyRef[];
  ways: Way[];
}

export interface Line { effect: 'ALLOW' | 'DENY' | 'LIMIT' | 'UNKNOWN'; ports: string; text: string; policy: PolicyRef | null; rule: string }
export interface Side { subject: string; pod: string; state: State; lines: Line[] }

export interface Explanation {
  from: string;
  to: string;
  state: State;
  visible: State | null;
  allowed: string;
  limited: string;
  blocked: string;
  unknown: string;
  egress: Side | null;
  ingress: Side | null;
  notes: string[];
  /** The way in from outside that the answer is about; empty when it is about none. */
  path: string[];
}

export interface SessionInfo { username: string; cluster: string; apiUrl: string }

// ---- editing policies ------------------------------------------------------------------

export interface Peer {
  kind: 'PODS' | 'NAMESPACE' | 'BLOCK';
  namespaceLabels: Record<string, string>;
  podLabels: Record<string, string>;
  cidr: string | null;
  except: string[];
}
export interface Port { protocol: string; port: string; endPort: number | null }
export interface Rule { peers: Peer[]; ports: Port[] }
/** A NetworkPolicy in the terms of the form; a null direction is left alone by the policy. */
export interface Intent {
  namespace: string;
  name: string;
  pods: Record<string, string>;
  ingress: { rules: Rule[] } | null;
  egress: { rules: Rule[] } | null;
}
export interface PolicySource {
  yaml: string;
  kind: string;
  apiVersion: string;
  namespace: string;
  name: string;
  intent: Intent | null;
  reasons: string[];
  managedBy: string[];
  resourceVersion: string;
}
export interface ListedPolicy {
  kind: string;
  label: string;
  apiVersion: string;
  namespace: string;
  name: string;
  writable: boolean;
}
export interface PolicyOptions {
  namespaces: { name: string; labels: Record<string, string>; pods: { workload: string; labels: Record<string, string> }[] }[];
  dns: Rule;
  internalCidrs: string[];
}
export interface PolicyChange {
  from: string;
  to: string;
  effect: 'OPENS' | 'CLOSES' | 'CHANGES';
  before: State;
  beforePorts: string;
  after: State;
  afterPorts: string;
}
export interface Proposal {
  id: string;
  revision: number;
  create: boolean;
  kind: string;
  label: string;
  apiVersion: string;
  namespace: string;
  name: string;
  summary: string;
  yaml: string;
  before: string | null;
  effect: PolicyEffect;
  managedBy: string[];
  status: 'PENDING' | 'APPLYING' | 'APPLIED' | 'DENIED' | 'REPLACED' | 'OUTDATED';
}
export interface ChatEntry {
  kind: 'user' | 'assistant' | 'step' | 'proposal' | 'note' | 'error';
  text: string;
  proposal: Proposal | null;
}
export interface AssistantState {
  custom: boolean;
  configured: boolean;
  provided: boolean;
  baseUrl: string;
  model: string;
  hasKey: boolean;
  busy: boolean;
  entries: ChatEntry[];
}

export interface PolicyEffect {
  changes: PolicyChange[];
  total: number;
  warnings: { code: string; text: string; fix: Rule | null }[];
}
