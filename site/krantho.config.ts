import { defineKranthoConfig } from '@krantho/config'

const description =
  'A Java library that writes and reads ordered streams of raw data messages through one API, kept in PostgreSQL, ' +
  'a local folder, Google Cloud Storage or Amazon S3.'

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
            operatingSystem: 'Any with Java 17 or later',
            programmingLanguage: 'Java',
            license: 'https://www.apache.org/licenses/LICENSE-2.0',
            author: { '@type': 'Organization', name: 'Descoped', url: 'https://descoped.io' },
          },
        },
      ],
    },
    collections: { docs: ['TechArticle'], modules: ['TechArticle'] },
  },
})
