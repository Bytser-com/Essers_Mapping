// E2E tests for story IT2627T06-155, in a real browser:
// "Als analist wil ik een mislukte AI-run opnieuw kunnen starten vanuit het proposal-overzicht".
//
// No backend is needed: page.route answers the Version_Control list and the /ai-retry endpoints
// of Mapping_Proposal and Mapping_Converter.

import { expect, test, type Page } from '@playwright/test'
import { seedOidcSession } from './authHelpers'

test.beforeEach(async ({ page }) => {
  await seedOidcSession(page)
})

test.use({ timezoneId: 'Europe/Brussels', locale: 'nl-BE' })

const PROPOSALS_API = '**/proposals*'
const PROPOSAL_RETRY_API = '**/api/proposal/ai-retry*'
const CONVERTER_RETRY_API = '**/api/converter/ai-retry*'

type Proposal = {
  id: string
  customer: string
  version: number
  proposal_type: string
  uploaded_at: string
  status: string
  ai_status: string | null
  can_open: boolean
}

function proposal(customer: string, overrides: Partial<Proposal> = {}): Proposal {
  const folder = customer.toLowerCase().replace(/[^a-z0-9]+/g, '-')
  const version = overrides.version ?? 1
  const proposalType = overrides.proposal_type ?? 'inbound'
  return {
    id: `${folder}/v${version}/${proposalType}`,
    customer,
    version,
    proposal_type: proposalType,
    uploaded_at: '2026-11-20T10:00:00+01:00',
    status: 'READY_FOR_REVIEW',
    ai_status: null,
    can_open: true,
    ...overrides,
  }
}

type Backend = { retryUrls: string[] }

// Plays the backend: the list, and both retry endpoints. A successful retry sets the row to RUNNING.
async function mockBackend(page: Page, initial: Proposal[], retryStatus = 200): Promise<Backend> {
  const backend: Backend = { retryUrls: [] }
  let proposals = [...initial]

  await page.route(PROPOSALS_API, (route) => {
    if (route.request().resourceType() !== 'fetch') {
      return route.continue()
    }
    return route.fulfill({ json: { total: proposals.length, proposals } })
  })

  const retry = (route: Parameters<Parameters<Page['route']>[1]>[0]) => {
    backend.retryUrls.push(route.request().url())
    if (retryStatus !== 200) {
      return route.fulfill({ status: retryStatus, json: { detail: 'Opnieuw proberen mislukt: storage niet bereikbaar.' } })
    }
    proposals = proposals.map((p) => (p.ai_status === 'FAILED' ? { ...p, ai_status: 'RUNNING' } : p))
    return route.fulfill({ json: { status: 'ok', retried_count: 1, retried_proposals: [] } })
  }
  await page.route(PROPOSAL_RETRY_API, retry)
  await page.route(CONVERTER_RETRY_API, retry)

  return backend
}

function rowOf(page: Page, customer: string) {
  return page.getByRole('row').filter({ has: page.getByRole('cell', { name: customer, exact: true }) })
}

const arrow = (page: Page, customer: string) =>
  rowOf(page, customer).getByRole('button', { name: 'Meer opties voor opnieuw proberen' })
const menuItem = (page: Page, customer: string) =>
  rowOf(page, customer).getByRole('button', { name: 'Opnieuw proberen', exact: true })

test.describe('E2E - Retry a failed AI run from the overview (story 155)', () => {
  test('a failed proposal shows the arrow, other rows only "Openen"', async ({ page }) => {
    await mockBackend(page, [
      proposal('Klant A', { status: 'AI_GENERATING', ai_status: 'FAILED', can_open: false }),
      proposal('Klant B'),
      proposal('Klant C', { status: 'AI_GENERATING', ai_status: 'RUNNING', can_open: false }),
    ])
    await page.goto('/')

    await expect(arrow(page, 'Klant A')).toBeVisible()
    await expect(rowOf(page, 'Klant A').getByRole('button', { name: 'Openen' })).toBeVisible()
    await expect(arrow(page, 'Klant B')).toHaveCount(0)
    await expect(arrow(page, 'Klant C')).toHaveCount(0)
    // The menu is closed until the arrow is clicked
    await expect(menuItem(page, 'Klant A')).toBeHidden()
  })

  test('failed generation: arrow -> "Opnieuw proberen" -> row shows "Bezig" without the arrow', async ({ page }) => {
    const backend = await mockBackend(page, [
      proposal('Klant A', { status: 'AI_GENERATING', ai_status: 'FAILED', can_open: false }),
    ])
    await page.goto('/')
    await expect(rowOf(page, 'Klant A').getByText('Mislukt')).toBeVisible()

    await arrow(page, 'Klant A').click()
    await expect(menuItem(page, 'Klant A')).toBeVisible()
    await menuItem(page, 'Klant A').click()

    await expect(rowOf(page, 'Klant A').getByText('Bezig')).toBeVisible()
    await expect(arrow(page, 'Klant A')).toHaveCount(0)
    expect(backend.retryUrls).toHaveLength(1)
    const url = new URL(backend.retryUrls[0]!)
    expect(url.pathname).toBe('/api/proposal/ai-retry')
    expect(Object.fromEntries(url.searchParams)).toEqual({ customer: 'klant-a', version: '1', proposalType: 'inbound' })
  })

  test('failed AI review: the retry goes to the converter', async ({ page }) => {
    const backend = await mockBackend(page, [
      proposal('Klant B', { version: 2, proposal_type: 'outbound', status: 'IN_REVIEW', ai_status: 'FAILED' }),
    ])
    await page.goto('/')

    await arrow(page, 'Klant B').click()
    await menuItem(page, 'Klant B').click()

    await expect(rowOf(page, 'Klant B').getByText('Bezig')).toBeVisible()
    await expect(arrow(page, 'Klant B')).toHaveCount(0)
    const url = new URL(backend.retryUrls[0]!)
    expect(url.pathname).toBe('/api/converter/ai-retry')
    expect(Object.fromEntries(url.searchParams)).toEqual({ company: 'klant-b', version: 'v2', proposalType: 'outbound' })
  })

  test('a failed retry shows the error alert and the arrow stays', async ({ page }) => {
    const backend = await mockBackend(
      page,
      [proposal('Klant A', { status: 'AI_GENERATING', ai_status: 'FAILED', can_open: false })],
      502,
    )
    await page.goto('/')

    await arrow(page, 'Klant A').click()
    await menuItem(page, 'Klant A').click()

    const alert = page.getByTestId('proposal-overview').getByRole('alert')
    await expect(alert).toBeVisible()
    await expect(alert).toContainText('Opnieuw proberen mislukt: storage niet bereikbaar.')
    await expect(arrow(page, 'Klant A')).toBeVisible()
    await expect(arrow(page, 'Klant A')).toBeEnabled()
    await expect(rowOf(page, 'Klant A').getByText('Mislukt')).toBeVisible()
    expect(backend.retryUrls).toHaveLength(1)
  })
})
