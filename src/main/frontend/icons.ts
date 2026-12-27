import { h } from './dom';

/** The Kubernetes project's own icons, so that kinds are recognised at a glance. */
const FILES: Record<string, string> = {
  Deployment: 'deploy', DeploymentConfig: 'deploy', StatefulSet: 'sts', DaemonSet: 'ds', ReplicaSet: 'rs',
  Job: 'job', CronJob: 'cronjob', Pod: 'pod', Service: 'svc', Ingress: 'ing', NetworkPolicy: 'netpol', Namespace: 'ns'
};

/** Kinds without an icon of their own are shown as the pods they are. */
export const iconUrl = (kind: string) => `/assets/k8s/${FILES[kind] ?? 'pod'}.svg`;

/** @param labelled true when no text beside the icon names the kind */
export function kindIcon(kind: string, labelled = true): HTMLImageElement {
  return h('img', {
    class: 'kind-icon', src: iconUrl(kind), alt: labelled ? kind : '', title: labelled ? kind : undefined,
    draggable: 'false'
  });
}

/** The kind in a workload or pod id, "w:namespace/Kind/name". */
export const kindOf = (id: string) => id.split('/')[1] ?? 'Pod';
