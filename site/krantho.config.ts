import { defineKranthoConfig } from '@krantho/config'

const description =
  'Ordered event streams on object storage: an append-only log of events with their data and per-topic metadata, ' +
  'kept in Amazon S3, Google Cloud Storage, a local folder or PostgreSQL, for Java 17, Rust, Python, TypeScript and Go.'

/**
 * The site of the rawdata client: a landing page and the documentation. The documentation pages are the markdown files
 * in ../docs, the same files GitHub shows in the repository. The Pages workflow sets KRANTHO_SITE_BASE_URL to the
 * address Pages serves the site at; its path is the path every page is served under.
 */
export default defineKranthoConfig({
  site: {
    domain: 'localhost',
    name: 'Rawdata Client',
    description,
    language: 'en',
    baseUrl: 'http://localhost:3000',
  },
  // The folder whose git history dates each page
  paths: { contentDir: '../docs' },
  // The markdown files are the content: no database, every page written at build
  persistence: { provider: 'filesystem' },
  cache: { pages: 'none' },
  // The docs hold names such as @ProviderName: no @field substitution
  content: { atNotation: false },
  // The structured data each page carries
  seo: {
    identity: 'SoftwareApplication',
    // What the site is about, with only what the repository says; on every page's graph
    site: {
      entities: [
        {
          '@type': 'SoftwareApplication',
          properties: {
            name: 'Descoped Rawdata Client',
            description,
            applicationCategory: 'DeveloperApplication',
            // Java needs Java 17; the other clients download a runtime built for these platforms (runtimes.yml)
            operatingSystem: 'Java: any with Java 17 or later; Rust, Python, TypeScript and Go: Linux (x64, arm64), macOS (arm64), Windows (x64)',
            programmingLanguage: ['Java', 'Rust', 'Python', 'TypeScript', 'Go'],
            license: 'https://www.apache.org/licenses/LICENSE-2.0',
            author: { '@type': 'Organization', name: 'Descoped', url: 'https://descoped.io' },
          },
        },
      ],
    },
    collections: { docs: ['TechArticle'], modules: ['TechArticle'] },
  },
})
