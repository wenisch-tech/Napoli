/**
 * Node ids are "internet", "ns:name", "w:namespace/Kind/name", "gw:key" and, for a single pod,
 * "p:namespace/Kind/name/pod".
 */

export const podId = (workload: string, pod: string) => `p:${workload.slice(2)}/${pod}`;

export const podName = (id: string) => id.slice(id.lastIndexOf('/') + 1);

/** The workload a pod belongs to; any other id as it is. Policies treat a workload's pods alike. */
export const workloadOf = (id: string) => (id.startsWith('p:') ? `w:${id.slice(2, id.lastIndexOf('/'))}` : id);

/** The namespace a namespace, workload or pod id belongs to. */
export const namespaceOf = (id: string) =>
  id.startsWith('ns:') ? id.slice(3) : /^[wp]:/.test(id) ? id.slice(2).split('/')[0] : undefined;
