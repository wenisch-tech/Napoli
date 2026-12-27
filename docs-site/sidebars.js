/** @type {import('@docusaurus/plugin-content-docs').SidebarsConfig} */
const sidebars = {
  docs: [
    'index',
    {
      type: 'category', label: 'Installation', collapsed: false,
      items: ['installation/docker', 'installation/kubernetes', 'configuration'],
    },
    {
      type: 'category', label: 'Usage', collapsed: false,
      items: ['usage/signing-in', 'usage/views', 'usage/policies', 'usage/assistant'],
    },
    {
      type: 'category', label: 'Reference', collapsed: false,
      items: ['reference/verdicts', 'security', 'architecture', 'troubleshooting', 'development'],
    },
  ],
};
export default sidebars;
