import { expect, test } from '@playwright/test'
import { seedOidcSession } from './authHelpers'

test.beforeEach(async ({ page }) => {
  await seedOidcSession(page)
  await page.route('**/api/version-control/**', (route) => route.fulfill({ json: [] }))
})

// E2E tests for the sidebar.
// User story 59: a sidebar with all pages (TC-59-01 to TC-59-03)
// Each test has the key of its Test issue in Jira (Xray), so the results can be imported.

// Links a test to its Test issue in Xray
const xrayTest = (key) => ({ annotation: { type: 'test_key', description: key } })

test.describe('E2E - Sidebar', () => {
  test.beforeEach(async ({ page }) => {
    await page.goto('/')
  })

  test('TC-59-01 all pages are shown in the sidebar', xrayTest('IT2627T06-120'), async ({ page }) => {
    const sidebar = page.getByRole('navigation')

    await expect(sidebar.getByRole('link', { name: 'Proposals' })).toBeVisible()
    await expect(sidebar.getByRole('link', { name: 'Version Control' })).toBeVisible()
  })

  test('TC-59-02 the links in the sidebar open the right page', xrayTest('IT2627T06-121'), async ({ page }) => {
    const sidebar = page.getByRole('navigation')

    await sidebar.getByRole('link', { name: 'Version Control' }).click()
    await expect(page).toHaveURL(/\/version-control$/)
    await expect(page.getByTestId('home-page')).toHaveCount(0)

    await sidebar.getByRole('link', { name: 'Proposals' }).click()
    await expect(page).toHaveURL(/\/$/)
    await expect(page.getByTestId('home-page')).toBeVisible()
  })

  test('TC-59-03 the active page is marked in the sidebar', xrayTest('IT2627T06-122'), async ({ page }) => {
    const sidebar = page.getByRole('navigation')
    const home = sidebar.getByRole('link', { name: 'Proposals' })
    const versionControl = sidebar.getByRole('link', { name: 'Version Control' })

    // NavLink sets aria-current="page" on the link of the active page
    await expect(home).toHaveAttribute('aria-current', 'page')
    await expect(versionControl).not.toHaveAttribute('aria-current', 'page')

    await versionControl.click()
    await expect(versionControl).toHaveAttribute('aria-current', 'page')
    await expect(home).not.toHaveAttribute('aria-current', 'page')
  })

  test('TC-319-02 sidebar tree shows Bedrijf -> Type -> Versie and logo returns Home', xrayTest('IT2627T06-363'), async ({ page }) => {
    await page.route('**/api/version-control/**', (route) => {
      if (route.request().url().includes('/changes')) {
        return route.fulfill({ json: { company: 'nouryon', packageType: 'inbound', version: 'v2', isActive: false, changes: [] } })
      }
      return route.fulfill({ json: [] })
    })

    await page.goto('/package-versions/nouryon/inbound/v2')

    const tree = page.getByRole('list', { name: 'Huidige locatie in Version Control' })
    await expect(tree.getByRole('link', { name: 'nouryon' })).toBeVisible()
    await expect(tree.getByRole('link', { name: 'inbound' })).toBeVisible()
    await expect(tree.getByRole('link', { name: 'Versie 2' })).toHaveAttribute('aria-current', 'page')

    // Clicking customer filters Version Control and keeps customer node active until search is cleared
    await tree.getByRole('link', { name: 'nouryon' }).click()
    await expect(page).toHaveURL(/\/version-control\?klant=nouryon$/)
    const searchBox = page.getByRole('searchbox', { name: 'Zoek een klant op naam' })
    await expect(searchBox).toHaveValue('nouryon')

    await searchBox.fill('')
    await expect(page).toHaveURL(/\/version-control$/)
    await expect(page.getByRole('list', { name: 'Huidige locatie in Version Control' })).toHaveCount(0)

    // Clicking H.Essers logo navigates back to Home
    await page.getByRole('link', { name: 'Naar de hoofdpagina' }).click()
    await expect(page).toHaveURL(/\/$/)
    await expect(page.getByTestId('home-page')).toBeVisible()
  })

  test('TC-319-03 Backspace steps one level higher in hierarchy and edits text inside inputs', xrayTest('IT2627T06-364'), async ({ page }) => {
    await page.route('**/api/version-control/**', (route) => {
      if (route.request().url().includes('/changes')) {
        return route.fulfill({ json: { company: 'nouryon', packageType: 'inbound', version: 'v2', isActive: false, changes: [] } })
      }
      if (route.request().url().includes('/proposals')) {
        return route.fulfill({
          json: {
            klant: 'nouryon',
            versie: 1,
            status: 'In review',
            statusCode: 'IN_REVIEW',
            geupload: '2026-10-17T13:20:00',
            proposalType: 'inbound',
            mappings: [],
          },
        })
      }
      return route.fulfill({ json: [] })
    })

    // Step up the Version Control hierarchy via Backspace: v2 -> inbound -> ?klant=nouryon
    await page.goto('/package-versions/nouryon/inbound/v2')
    await page.locator('h1').click()
    await page.keyboard.press('Backspace')
    await expect(page).toHaveURL(/\/package-versions\/nouryon\/inbound$/)
    await expect(page.getByRole('heading', { name: 'Versiegeschiedenis' })).toBeVisible()

    await page.keyboard.press('Backspace')
    await expect(page).toHaveURL(/\/version-control\?klant=nouryon$/)

    // Inside search box: typing & Backspace edit text instead of stepping up (and clear ?klant=)
    const searchBox = page.getByRole('searchbox', { name: 'Zoek een klant op naam' })
    await searchBox.fill('abc')
    await searchBox.press('Backspace')
    await expect(searchBox).toHaveValue('ab')
    await expect(page).toHaveURL(/\/version-control$/)

    // Outside inputs on /version-control: Backspace steps up to Home
    await page.locator('h1').click()
    await page.keyboard.press('Backspace')
    await expect(page).toHaveURL(/\/$/)
    await expect(page.getByTestId('home-page')).toBeVisible()

    // On a proposal page: 1 sublevel under Home ("nouryon · inbound"), Backspace steps up to Home
    await page.goto('/proposals/nouryon?proposalType=inbound')
    const homeTree = page.getByRole('list', { name: 'Huidige locatie in Proposals' })
    await expect(homeTree.getByRole('link', { name: 'nouryon · inbound' })).toHaveAttribute('aria-current', 'page')

    await page.locator('h1').click()
    await page.keyboard.press('Backspace')
    await expect(page).toHaveURL(/\/$/)
    await expect(page.getByTestId('home-page')).toBeVisible()
  })
})
