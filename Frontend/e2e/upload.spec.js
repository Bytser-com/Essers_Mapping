import { expect, test } from '@playwright/test'
import { seedOidcSession } from './authHelpers'

test.beforeEach(async ({ page }) => {
  await seedOidcSession(page)
})

// E2E tests for the upload card on the Home page.
// User story 48: fill in the customer before uploading (TC-48-01 to TC-48-03)
// User story 60: upload an XML file via the dashboard (TC-60-01 and TC-60-03)
// The upload API (POST /upload) is replaced by a fake response with page.route,
// so these tests run without the Mapping Proposal API.
// Each test has the key of its Test issue in Jira (Xray), so the results can be imported.

// Links a test to its Test issue in Xray
const xrayTest = (key) => ({ annotation: { type: 'test_key', description: key } })

const xmlFile = {
  name: 'ostavel_levering_001.xml',
  mimeType: 'text/xml',
  buffer: Buffer.from('<root />'),
}

const secondXmlFile = {
  name: 'ostavel_levering_002.xml',
  mimeType: 'text/xml',
  buffer: Buffer.from('<root />'),
}

const pdfFile = {
  name: 'ostavel_levering_001.pdf',
  mimeType: 'application/pdf',
  buffer: Buffer.from('%PDF'),
}

test.describe('E2E - Upload card on the Home page', () => {
  // Counts the requests the page sends to the upload API
  let uploadRequests

  test.beforeEach(async ({ page }) => {
    uploadRequests = 0
    await page.route('**/proposals*', (route) => route.fulfill({ status: 200, json: [] }))
    await page.route('**/upload', (route) => {
      uploadRequests++
      return route.fulfill({
        status: 201,
        headers: { 'Access-Control-Allow-Origin': '*' },
        json: { upload_id: 'test-upload', customer: 'Ostavel', files: [xmlFile.name] },
      })
    })
    await page.goto('/')
  })

  test('TC-48-01 upload is not possible with an empty customer name', xrayTest('IT2627T06-94'), async ({ page }) => {
    await page.getByTestId('file-input').setInputFiles(xmlFile)
    await page.getByRole('button', { name: 'Uploaden' }).click()

    await expect(page.getByRole('alert')).toBeVisible()
    expect(uploadRequests).toBe(0)
  })

  test('TC-48-02 the missing customer name is shown', xrayTest('IT2627T06-95'), async ({ page }) => {
    await page.getByTestId('file-input').setInputFiles(xmlFile)
    await page.getByRole('button', { name: 'Uploaden' }).click()

    await expect(page.getByRole('alert')).toContainText('Vul eerst een klant in.')
  })

  test('TC-48-03 upload works with a customer name and an XML file', xrayTest('IT2627T06-96'), async ({ page }) => {
    await page.getByLabel('Klantnaam').fill('Ostavel')
    await page.getByLabel('Type').selectOption('Inbound')
    await page.getByTestId('file-input').setInputFiles(xmlFile)
    await page.getByRole('button', { name: 'Uploaden' }).click()

    await expect(page.getByRole('status')).toBeVisible()
    expect(uploadRequests).toBe(1)
  })

  test('TC-60-01 a message is shown after a successful XML upload', xrayTest('IT2627T06-90'), async ({ page }) => {
    await page.getByLabel('Klantnaam').fill('Ostavel')
    await page.getByLabel('Type').selectOption('Inbound')
    // Two XML files are uploaded at the same time
    await page.getByTestId('file-input').setInputFiles([xmlFile, secondXmlFile])
    await expect(page.getByRole('listitem')).toContainText([xmlFile.name, secondXmlFile.name])
    await page.getByRole('button', { name: 'Uploaden' }).click()

    await expect(page.getByRole('status')).toContainText(
      'Upload gelukt. De AI is bezig met een mapping proposal voor Ostavel.',
    )
    // Both files go in one request: one upload gives one proposal
    expect(uploadRequests).toBe(1)
  })

  test('TC-60-03 a file that is not XML is rejected', xrayTest('IT2627T06-93'), async ({ page }) => {
    await page.getByLabel('Klantnaam').fill('Ostavel')
    await page.getByLabel('Type').selectOption('Inbound')

    // No file chosen yet
    await page.getByRole('button', { name: 'Uploaden' }).click()
    await expect(page.getByRole('alert')).toContainText('Upload mislukt: kies eerst een XML-bestand.')

    // A PDF file instead of an XML file
    await page.getByTestId('file-input').setInputFiles(pdfFile)
    await page.getByRole('button', { name: 'Uploaden' }).click()

    await expect(page.getByRole('alert')).toContainText('Upload mislukt: dit is geen XML-bestand.')

    // An XML file together with a PDF file: nothing is uploaded
    await page.getByTestId('file-input').setInputFiles([xmlFile, pdfFile])
    await page.getByRole('button', { name: 'Uploaden' }).click()

    await expect(page.getByRole('alert')).toContainText('Upload mislukt: dit is geen XML-bestand.')
    expect(uploadRequests).toBe(0)
  })
})
