package tech.wenisch.napoli.model;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

public record Pod(
        String namespace,
        String name,
        Map<String, String> labels,
        List<String> ips,
        boolean hostNetwork,
        String serviceAccount,
        List<ContainerPort> ports,
        String workloadKind,
        String workloadName,
        String nodeName,
        boolean ready) {

    /** Labels that stay when a workload is rolled out again, the ones worth selecting by. */
    public Map<String, String> stableLabels() {
        Map<String, String> stable = new TreeMap<>(labels);
        stable.keySet().removeIf(k -> k.equals("pod-template-hash") || k.equals("controller-revision-hash")
                || k.equals("pod-template-generation") || k.endsWith("job-name") || k.endsWith("controller-uid")
                || k.equals("statefulset.kubernetes.io/pod-name") || k.equals("apps.kubernetes.io/pod-index"));
        return stable;
    }

    public String workloadId() {
        return namespace + "/" + workloadKind + "/" + workloadName;
    }
}
