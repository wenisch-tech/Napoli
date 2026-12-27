// @ts-check
import { themes as prismThemes } from 'prism-react-renderer';

/** @type {import('@docusaurus/types').Config} */
const config = {
  title: 'Napoli',
  tagline: 'See and shape network traffic in Kubernetes and OpenShift',
  favicon: 'img/favicon.svg',
  // Served at https://wenisch-tech.github.io/Napoli/ (GitHub Pages) and, through the workflow's
  // environment, under wenisch.tech.
  url: process.env.DOCS_URL || 'https://wenisch-tech.github.io',
  baseUrl: process.env.DOCS_BASE_URL || '/Napoli/',
  organizationName: 'wenisch-tech',
  projectName: 'Napoli',
  onBrokenLinks: 'throw',
  onBrokenAnchors: 'warn',
  trailingSlash: true,

  markdown: {
    format: 'detect',
    mermaid: true,
    hooks: { onBrokenMarkdownLinks: 'throw' },
  },
  themes: [
    '@docusaurus/theme-mermaid',
    [
      '@easyops-cn/docusaurus-search-local',
      { hashed: true, docsDir: '../docs', indexBlog: false, docsRouteBasePath: '/', highlightSearchTermsOnTargetPage: true },
    ],
  ],

  presets: [
    [
      'classic',
      /** @type {import('@docusaurus/preset-classic').Options} */
      ({
        docs: {
          path: '../docs',
          routeBasePath: '/',
          sidebarPath: './sidebars.js',
          editUrl: 'https://github.com/wenisch-tech/Napoli/edit/main/docs/',
        },
        blog: false,
        theme: { customCss: './src/css/custom.css' },
      }),
    ],
  ],

  themeConfig: /** @type {import('@docusaurus/preset-classic').ThemeConfig} */ ({
    image: 'img/social-card.png',
    colorMode: { defaultMode: 'dark', respectPrefersColorScheme: true },
    navbar: {
      title: 'Napoli',
      logo: { alt: 'Napoli', src: 'img/favicon.svg' },
      items: [
        { type: 'docSidebar', sidebarId: 'docs', position: 'left', label: 'Documentation' },
        { href: 'https://github.com/wenisch-tech/Napoli', label: 'GitHub', position: 'right' },
      ],
    },
    footer: {
      style: 'dark',
      copyright:
        'Napoli is open source, licensed under AGPL-3.0.<br/>' +
        '<a href="https://github.com/wenisch-tech/Napoli">GitHub</a> · ' +
        '<a href="https://github.com/wenisch-tech/Napoli/issues/new">Report a bug</a>',
    },
    docs: { sidebar: { hideable: true } },
    tableOfContents: { minHeadingLevel: 2, maxHeadingLevel: 3 },
    prism: {
      theme: prismThemes.github,
      darkTheme: prismThemes.dracula,
      additionalLanguages: ['bash', 'yaml', 'java', 'properties', 'json', 'docker'],
    },
    mermaid: { theme: { light: 'neutral', dark: 'dark' } },
  }),
};

export default config;
