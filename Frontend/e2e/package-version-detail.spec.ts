// E2E tests for the page of one version of a mapping package, in a real browser.
// User story 62: "Als analist wil ik een versie van een mapping package openen en zien wat er
// veranderd is tegenover de vorige versie."
//
// No backend is needed: page.route answers /api/version-control/packages/versions/changes the way the
// Version_Control backend does. What only the backend decides (which mappings changed, the previous
// version) is tested with JUnit in the Version_Control backend.

import { expect, test, type Locator, type Page } from '@playwright/test'

// Dates are shown in the browser's timezone: use the one of the analisten.
test.use({ timezoneId: 'Europe/Brussels', locale: 'nl-BE' })

const CHANGES_API = '**/api/version-control/packages/versions/changes*'
// "*" stops at a "/": the versions API does not catch /versions/changes
const VERSIONS_API = '**/api/version-control/packages/versions*'
const PACKAGES_API = '**/api/version-control/packages*'
const DETAIL_PAGE = '/package-versions/brevalis/inbound/v3'

// Background colours of the highlighted differences: removed red, added green
const RED = 'rgb(255, 206, 203)' // #ffcecb
const GREEN = 'rgb(171, 242, 188)' // #abf2bc

type MappingChange = {
  mapping: string
  oldValue: string | null
  newValue: string | null
}

type PackageVersionDetail = {
  version: string
  isActive: boolean
  createdAt: string | null
  createdBy: string | null
  description: string | null
  previousVersion: string | null
  changes: MappingChange[]
}

const CHANGED: MappingChange = { mapping: 'Order/Klant/Naam', oldValue: '/order/customer/name', newValue: '/order/client/name' }
const ADDED: MappingChange = { mapping: 'Order/Referentie', oldValue: null, newValue: '/order/reference' }
const REMOVED: MappingChange = { mapping: 'Order/Opmerking', oldValue: '/order/remark', newValue: null }

function versionDetail(version: string, overrides: Partial<PackageVersionDetail> = {}): PackageVersionDetail {
  return {
    version,
    isActive: false,
    createdAt: '2026-11-12T14:32:00+01:00',
    createdBy: 'analist_b',
    description: null,
    previousVersion: 'v2',
    changes: [CHANGED, ADDED, REMOVED],
    ...overrides,
  }
}

// Answers the changes API with the given responses, one per request; the last one keeps
// repeating. A number is answered as an HTTP error with that status.
async function mockVersionDetail(page: Page, ...responses: Array<PackageVersionDetail | number>): Promise<() => number> {
  let calls = 0
  await page.route(CHANGES_API, (route) => {
    const response = responses[Math.min(calls, responses.length - 1)]
    calls += 1
    if (typeof response === 'number') {
      return route.fulfill({
        status: response,
        json: { title: 'SFTP Storage Error', detail: 'Unable to read the version from SFTP storage' },
      })
    }
    return route.fulfill({ json: response })
  })
  return () => calls
}

// A path wraps after every "/" thanks to an invisible ​: leave it out to compare the text
async function plainText(locator: Locator) {
  return (await locator.textContent())?.replaceAll('​', '') ?? ''
}

function breadcrumb(page: Page) {
  return page.getByRole('main').getByRole('navigation')
}

function rowOf(page: Page, mapping: string) {
  return page.getByRole('row').filter({ hasText: mapping.split('/').at(-1)! })
}

test.describe('E2E - One version of a mapping package', () => {
  test('the page shows the version number, the approval, the breadcrumb and the description', async ({ page }) => {
    await mockVersionDetail(page, versionDetail('v3', { isActive: true, description: '2 mappings gewijzigd' }))

    await page.goto(DETAIL_PAGE)

    await expect(page.getByRole('heading', { level: 1, name: 'Versie 3' })).toBeVisible()
    await expect(page.getByText('Actief', { exact: true })).toBeVisible()
    await expect(page.getByText('Goedgekeurd door analist_b op 12/11/2026 om 14:32')).toBeVisible()
    await expect(breadcrumb(page).getByRole('link', { name: 'Version Control' })).toBeVisible()
    await expect(breadcrumb(page).getByRole('link', { name: 'brevalis' })).toBeVisible()
    await expect(breadcrumb(page)).toContainText('Versie 3')
    await expect(page.getByText('Omschrijving van de wijziging')).toBeVisible()
    await expect(page.getByText('2 mappings gewijzigd')).toBeVisible()
  })

  test('the changes are shown next to each other with the differences highlighted', async ({ page }) => {
    await mockVersionDetail(page, versionDetail('v3'))

    await page.goto(DETAIL_PAGE)

    await expect(page.getByRole('heading', { name: 'Wijzigingen tegenover versie 2' })).toBeVisible()
    await expect(page.getByRole('columnheader')).toHaveText(['MAPPING', 'OUDE WAARDE (A)', 'NIEUWE WAARDE (B)'])
    await expect(page.getByRole('row')).toHaveCount(4) // header + 3 changes

    // Changed: old and new value, only the characters that differ are highlighted
    const changed = rowOf(page, CHANGED.mapping).getByRole('cell')
    expect(await plainText(changed.nth(1))).toBe('/order/customer/name')
    expect(await plainText(changed.nth(2))).toBe('/order/client/name')
    await expect(changed.nth(1).locator('mark')).toHaveText('ustomer')
    await expect(changed.nth(2).locator('mark')).toHaveText('lient')
    await expect(changed.nth(1).locator('mark')).toHaveCSS('background-color', RED)
    await expect(changed.nth(2).locator('mark')).toHaveCSS('background-color', GREEN)

    // Added: no old value, the whole new value is highlighted in green
    const added = rowOf(page, ADDED.mapping).getByRole('cell')
    await expect(added.nth(1)).toHaveText('—')
    await expect(added.nth(1).locator('mark')).toHaveCount(0)
    expect(await plainText(added.nth(2).locator('mark'))).toBe('/order/reference')
    await expect(added.nth(2).locator('mark')).toHaveCSS('background-color', GREEN)

    // Removed: no new value, the whole old value is highlighted in red
    const removed = rowOf(page, REMOVED.mapping).getByRole('cell')
    expect(await plainText(removed.nth(1).locator('mark'))).toBe('/order/remark')
    await expect(removed.nth(1).locator('mark')).toHaveCSS('background-color', RED)
    await expect(removed.nth(2)).toHaveText('—')
    await expect(removed.nth(2).locator('mark')).toHaveCount(0)
  })

  test('the first version says there is no previous version and shows the complete mapping', async ({ page }) => {
    await mockVersionDetail(
      page,
      versionDetail('v1', {
        previousVersion: null,
        changes: [
          { mapping: 'Order/Klant/Naam', oldValue: null, newValue: '/order/customer/name' },
          { mapping: 'Order/Opmerking', oldValue: null, newValue: '/order/remark' },
        ],
      }),
    )

    await page.goto('/package-versions/brevalis/inbound/v1')

    await expect(page.getByRole('heading', { level: 1, name: 'Versie 1' })).toBeVisible()
    await expect(page.getByText('Eerste versie, er is geen vorige versie om mee te vergelijken')).toBeVisible()
    await expect(page.getByRole('heading', { name: /^Wijzigingen tegenover/ })).toHaveCount(0)
    await expect(page.getByRole('row')).toHaveCount(3) // header + 2 mappings
    await expect(rowOf(page, 'Order/Klant/Naam').getByRole('cell').nth(1)).toHaveText('—')
    await expect(rowOf(page, 'Order/Opmerking').getByRole('cell').nth(1)).toHaveText('—')
  })

  test('without changes "Geen wijzigingen tegenover versie 2" is shown without a table', async ({ page }) => {
    await mockVersionDetail(page, versionDetail('v3', { changes: [] }))

    await page.goto(DETAIL_PAGE)

    await expect(page.getByText('Geen wijzigingen tegenover versie 2')).toBeVisible()
    await expect(page.getByRole('table')).toHaveCount(0)
  })

  test('"Openen" in the version history opens the version and the breadcrumb goes back', async ({ page }) => {
    await mockVersionDetail(page, versionDetail('v3'))
    await page.route(VERSIONS_API, (route) =>
      route.fulfill({
        json: [
          { version: 'v3', isActive: false, createdAt: '2026-11-12T14:32:00+01:00', createdBy: 'analist_b', description: null },
          { version: 'v2', isActive: true, createdAt: '2026-10-02T10:00:00+02:00', createdBy: 'analist_a', description: null },
        ],
      }),
    )
    await page.route(PACKAGES_API, (route) => route.fulfill({ json: [] }))

    await page.goto('/package-versions/brevalis/inbound')
    const changesRequest = page.waitForRequest(CHANGES_API)
    await page.getByRole('row').filter({ hasText: 'v3' }).getByRole('button', { name: 'Openen' }).click()

    await expect(page).toHaveURL(/\/package-versions\/brevalis\/inbound\/v3$/)
    const params = new URL((await changesRequest).url()).searchParams
    expect(params.get('company')).toBe('brevalis')
    expect(params.get('packageType')).toBe('inbound')
    expect(params.get('version')).toBe('v3')
    await expect(page.getByRole('heading', { level: 1, name: 'Versie 3' })).toBeVisible()

    // Back to the version history via the company in the breadcrumb
    await breadcrumb(page).getByRole('link', { name: 'brevalis' }).click()
    await expect(page).toHaveURL(/\/package-versions\/brevalis\/inbound$/)
    await expect(page.getByRole('heading', { name: 'Versiegeschiedenis' })).toBeVisible()

    // And to the overview via "Version Control"
    await page.getByRole('row').filter({ hasText: 'v3' }).getByRole('button', { name: 'Openen' }).click()
    await breadcrumb(page).getByRole('link', { name: 'Version Control' }).click()
    await expect(page).toHaveURL(/\/version-control$/)
    await expect(page.getByRole('heading', { name: 'Version Control' })).toBeVisible()
  })

  test('loading message, error with "Opnieuw proberen" and retry', async ({ page }) => {
    // First answer is slow, so the loading message can be seen; then 502 (SFTP unreachable)
    let calls = 0
    let releaseFirst: () => void = () => { }
    const firstAnswered = new Promise<void>((resolve) => (releaseFirst = resolve))
    await page.route(CHANGES_API, async (route) => {
      calls += 1
      if (calls === 1) {
        await firstAnswered
        return route.fulfill({ status: 502, json: { title: 'SFTP Storage Error' } })
      }
      return route.fulfill({ json: versionDetail('v3') })
    })

    await page.goto(DETAIL_PAGE)
    await expect(page.getByText('Versie laden…')).toBeVisible()
    releaseFirst()

    const alert = page.getByRole('alert')
    await expect(alert).toContainText('De versie kon niet geladen worden.')
    await expect(page.getByRole('table')).toHaveCount(0)

    await alert.getByRole('button', { name: 'Opnieuw proberen' }).click()

    await expect(page.getByRole('table')).toBeVisible()
    await expect(page.getByRole('alert')).toHaveCount(0)
  })

  test('the error stays visible when retrying fails again', async ({ page }) => {
    const calls = await mockVersionDetail(page, 502)

    await page.goto(DETAIL_PAGE)
    const alert = page.getByRole('alert')
    await expect(alert).toContainText('De versie kon niet geladen worden.')

    await alert.getByRole('button', { name: 'Opnieuw proberen' }).click()

    await expect.poll(calls).toBe(2)
    await expect(page.getByRole('alert')).toContainText('De versie kon niet geladen worden.')
  })

  test('long paths wrap inside their column and the page does not scroll horizontally', async ({ page }) => {
    const longPath = '/' + Array.from({ length: 30 }, (_, i) => `segment${i}`).join('/')
    await mockVersionDetail(
      page,
      versionDetail('v3', {
        changes: [{ mapping: `Order${longPath}`, oldValue: `${longPath}/old`, newValue: `${longPath}/new` }],
      }),
    )

    await page.goto(DETAIL_PAGE)
    await expect(page.getByRole('table')).toBeVisible()

    const cells = page.getByRole('row').nth(1).getByRole('cell')
    for (let i = 0; i < 3; i++) {
      // Wrapped text fits in its cell; text that does not wrap is wider than the cell
      expect(await cells.nth(i).evaluate((td) => td.scrollWidth <= td.clientWidth)).toBe(true)
      expect(await cells.nth(i).evaluate((td) => td.getBoundingClientRect().height > 40)).toBe(true)
    }
    expect(await page.evaluate(() => document.documentElement.scrollWidth <= document.documentElement.clientWidth)).toBe(true)
  })
})
