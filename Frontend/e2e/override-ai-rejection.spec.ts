// E2E tests for story IT2627T06-318, in a real browser:
// "Overschrijven": the analyst approves a proposal despite a content rejection by the AI review.
//
// No backend is needed: page.route answers the Version_Control and Mapping_Converter APIs.

import { expect, test, type Page } from '@playwright/test'
import { seedOidcSession } from './authHelpers'

test.beforeEach(async ({ page }) => {
  await seedOidcSession(page)
})

test.use({ timezoneId: 'Europe/Brussels', locale: 'nl-BE' })

const PROPOSALS_API = '**/proposals*'
const APPROVE_API = '**/api/converter/approve*'

const CUSTOMER = 'Klant C'
const FOLDER = 'klant-c'
const DESCRIPTION = 'Rij 2 klopt: bewust leeg gelaten'

const AI_REVIEW = {
  decision: 'REJECTED',
  summary: 'Tegenstrijdige mappings gevonden',
  findings: ['INCOTERMS1 twee keer gemapt'],
}

const MAPPINGS = [
  { id: 'MP-001', bronveld: 'Order/Nummer', doelveld: 'Ordernummer', zekerheid: 95, opmerking: '' },
]

type Backend = { approveBodies: Array<{ description?: string; override?: boolean }> }

// Plays the backend for one proposal of Klant C (v2, inbound).
async function mockBackend(page: Page, returned: boolean): Promise<Backend> {
  const backend: Backend = { approveBodies: [] }

  await page.route(PROPOSALS_API, (route) => {
    if (route.request().resourceType() !== 'fetch') {
      return route.continue()
    }
    const company = new URL(route.request().url()).searchParams.get('company')
    if (company) {
      return route.fulfill({
        json: {
          klant: CUSTOMER,
          versie: 2,
          geupload: '2026-11-20T10:00:00',
          proposalType: 'inbound',
          mappings: MAPPINGS,
          ...(returned
            ? { status: 'Teruggestuurd', statusCode: 'RETURNED', aiReview: AI_REVIEW }
            : { status: 'In review', statusCode: 'IN_REVIEW' }),
        },
      })
    }
    return route.fulfill({ json: { total: 0, proposals: [] } })
  })

  await page.route(APPROVE_API, (route) => {
    backend.approveBodies.push(route.request().postDataJSON() ?? {})
    return route.fulfill({
      json: {
        status: 'ACCEPTED',
        decision: 'ACCEPTED',
        review_status: 'SUCCEEDED',
        conversion_status: 'SUCCEEDED',
        company: FOLDER,
        version: 'v2',
        proposal_type: 'inbound',
        approval_description: DESCRIPTION,
        overridden: true,
      },
    })
  })

  return backend
}

const arrow = (page: Page) => page.getByRole('button', { name: 'Meer opties voor goedkeuren' })
const menuItem = (page: Page) => page.locator('#approve-menu').getByRole('button', { name: 'Overschrijven' })

test.describe('E2E - Override an AI rejection (story 318)', () => {
  test('returned proposal: arrow -> Overschrijven -> confirm -> Home with the success message', async ({ page }) => {
    const backend = await mockBackend(page, true)
    await page.goto(`/proposals/${FOLDER}?proposalType=inbound`)

    // The AI findings are shown and the menu is closed
    await expect(page.getByText(AI_REVIEW.findings[0]!)).toBeVisible()
    await expect(menuItem(page)).toBeHidden()

    // Arrow opens the menu with "Overschrijven"
    await arrow(page).click()
    await expect(menuItem(page)).toBeVisible()
    await menuItem(page).click()

    // The dialog in override mode
    const dialog = page.getByRole('dialog')
    await expect(dialog.getByRole('heading', { name: 'Voorstel goedkeuren ondanks de AI-afkeuring?' })).toBeVisible()
    await expect(dialog.getByText('De AI-controle heeft dit voorstel afgekeurd.')).toBeVisible()
    await dialog.getByRole('textbox', { name: 'Omschrijving' }).fill(DESCRIPTION)
    await dialog.getByRole('button', { name: 'Overschrijven' }).click()

    // Home with the success message
    await expect(page).toHaveURL('/')
    const banner = page.getByTestId('approval-success-banner')
    await expect(banner).toBeVisible()
    await expect(banner).toContainText('Voorstel goedgekeurd na overschrijving.')
    expect(backend.approveBodies).toEqual([{ description: DESCRIPTION, override: true }])
  })

  test('Escape closes the menu', async ({ page }) => {
    await mockBackend(page, true)
    await page.goto(`/proposals/${FOLDER}?proposalType=inbound`)

    await arrow(page).click()
    await expect(menuItem(page)).toBeVisible()
    await page.keyboard.press('Escape')

    await expect(menuItem(page)).toBeHidden()
    await expect(page.getByRole('dialog')).toHaveCount(0)
  })

  test('a normal proposal has no arrow', async ({ page }) => {
    await mockBackend(page, false)
    await page.goto(`/proposals/${FOLDER}?proposalType=inbound`)

    await expect(page.getByRole('button', { name: 'Goedkeuren', exact: true })).toBeEnabled()
    await expect(arrow(page)).toHaveCount(0)
    await expect(page.getByRole('button', { name: 'Overschrijven' })).toHaveCount(0)
  })
})
