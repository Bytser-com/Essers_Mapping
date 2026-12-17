import { expect, test, type Page } from '@playwright/test'
import { seedOidcSession } from './authHelpers'

test.beforeEach(async ({ page }) => {
  await seedOidcSession(page)
})

async function mockEmptyProposals(page: Page) {
  await page.route('**/proposals*', (route) => {
    if (route.request().resourceType() !== 'fetch') {
      return route.continue()
    }
    return route.fulfill({ json: { total: 0, proposals: [] } })
  })
}

test.describe('E2E - User settings: Dark mode & Multilanguage', () => {
  test('keeps dialog content clickable and closes with the backdrop or Escape', async ({ page }) => {
    await mockEmptyProposals(page)
    await page.goto('/')

    const settings = page.getByRole('button', { name: /Analist A/i })
    await settings.click()
    const dialog = page.getByRole('dialog')
    await dialog.getByRole('heading', { name: 'Analist A' }).click()
    await expect(dialog).toBeVisible()

    await page.getByRole('button', { name: 'Instellingen sluiten' }).click({ position: { x: 8, y: 8 } })
    await expect(dialog).not.toBeVisible()

    await settings.click()
    await expect(dialog).toBeVisible()
    await page.keyboard.press('Escape')
    await expect(dialog).not.toBeVisible()
  })

  test('toggles dark mode with readable contrast and persists across reload', async ({ page }) => {
    await mockEmptyProposals(page)
    await page.emulateMedia({ colorScheme: 'light' })
    await page.goto('/')

    await page.getByRole('button', { name: /Analist A/i }).click()
    const dialog = page.getByRole('dialog')
    await expect(dialog).toBeVisible()

    const darkToggle = dialog.getByRole('switch', { name: 'Donkere modus' })
    await expect(darkToggle).toHaveAttribute('aria-checked', 'false')

    await darkToggle.click()
    await expect(darkToggle).toHaveAttribute('aria-checked', 'true')

    const colors = await page.evaluate(() => ({
      meta: document.querySelector<HTMLMetaElement>('meta[name="color-scheme"]')?.content,
      bodyBg: getComputedStyle(document.body).backgroundColor,
      bodyColor: getComputedStyle(document.body).color,
      h1Color: getComputedStyle(document.querySelector('h1')!).color,
    }))
    expect(colors.meta).toBe('dark')
    expect(colors.bodyBg).toBe('rgb(17, 17, 20)')
    expect(colors.bodyColor).toBe('rgb(243, 243, 246)')
    expect(colors.h1Color).toBe('rgb(243, 243, 246)')

    // Persists after reload
    await page.reload()
    const reloadedBg = await page.evaluate(() => getComputedStyle(document.body).backgroundColor)
    expect(reloadedBg).toBe('rgb(17, 17, 20)')
  })

  test.describe('English browser default & manual switch to NL', () => {
    test.use({ locale: 'en-US' })

    test('opens in English by default, switches to NL via dropdown, and persists across reload', async ({ page }) => {
      await mockEmptyProposals(page)
      await page.goto('/')

      await expect(page.getByRole('heading', { name: 'Upload interface' })).toBeVisible()

      await page.getByRole('button', { name: /Analist A/i }).click()
      const dialog = page.getByRole('dialog')
      const languageSelect = dialog.getByRole('combobox', { name: 'Language' })
      await expect(languageSelect).toHaveValue('en')

      await languageSelect.selectOption('nl')
      await expect(dialog.getByRole('combobox', { name: 'Taal' })).toHaveValue('nl')
      await dialog.getByRole('button', { name: 'Sluiten' }).click()
      await expect(page.getByRole('heading', { name: 'Interface uploaden' })).toBeVisible()

      // Persists after reload
      await page.reload()
      await expect(page.getByRole('heading', { name: 'Interface uploaden' })).toBeVisible()
    })
  })
})
