/** What a networking.k8s.io/v1 NetworkPolicy may hold, for completion and checks while typing. */
const labels = { type: 'object', additionalProperties: { type: 'string' }, description: 'Labels that must all be present' };
const selector = (description: string) => ({
  type: 'object',
  description,
  additionalProperties: false,
  properties: {
    matchLabels: labels,
    matchExpressions: {
      type: 'array',
      items: {
        type: 'object', additionalProperties: false, required: ['key', 'operator'],
        properties: {
          key: { type: 'string' },
          operator: { enum: ['In', 'NotIn', 'Exists', 'DoesNotExist'] },
          values: { type: 'array', items: { type: 'string' } }
        }
      }
    }
  }
});
const peer = {
  type: 'object',
  additionalProperties: false,
  properties: {
    podSelector: selector('Which pods. Without namespaceSelector: pods of this namespace.'),
    namespaceSelector: selector('Which namespaces. Empty means all of them.'),
    ipBlock: {
      type: 'object', additionalProperties: false, required: ['cidr'],
      properties: {
        cidr: { type: 'string', description: 'An address range such as 10.0.0.0/8' },
        except: { type: 'array', items: { type: 'string' } }
      }
    }
  }
};
const ports = {
  type: 'array',
  description: 'Without ports, every port is allowed.',
  items: {
    type: 'object', additionalProperties: false,
    properties: {
      protocol: { enum: ['TCP', 'UDP', 'SCTP'] },
      port: { type: ['integer', 'string'], description: 'A number, or the name of a container port' },
      endPort: { type: 'integer' }
    }
  }
};
const rules = (field: 'from' | 'to') => ({
  type: 'array',
  description: `What is allowed. An empty rule allows everything.`,
  items: { type: 'object', additionalProperties: false, properties: { [field]: { type: 'array', items: peer }, ports } }
});

export const networkPolicySchema = {
  type: 'object' as const,
  additionalProperties: false,
  required: ['apiVersion', 'kind', 'metadata', 'spec'],
  properties: {
    apiVersion: { const: 'networking.k8s.io/v1' },
    kind: { const: 'NetworkPolicy' },
    metadata: {
      type: 'object' as const,
      required: ['name', 'namespace'],
      properties: {
        name: { type: 'string' as const }, namespace: { type: 'string' as const }, labels,
        annotations: { type: 'object' as const, additionalProperties: { type: 'string' as const } },
        resourceVersion: { type: 'string' as const, description: 'The version this edit is based on' }
      }
    },
    spec: {
      type: 'object' as const,
      additionalProperties: false,
      required: ['podSelector'],
      properties: {
        podSelector: selector('The pods the policy applies to. Empty means every pod in the namespace.'),
        policyTypes: { type: 'array' as const, items: { enum: ['Ingress', 'Egress'] } },
        ingress: rules('from'),
        egress: rules('to')
      }
    }
  }
};
