import { afterEach, describe, expect, it, vi } from 'vitest'
import { approveProposal, CONVERTER_API, deleteProposal, EXCEL_ONLY_MESSAGE, getProposal, getProposalFile, isExcelFile, retryAiReview, uploadProposalFile, VERSION_CONTROL_API } from '../../services/proposalService'
// Fake fetch response: only the fields proposalService reads
function respond(status: number, body?: unknown) {
  return vi.fn().mockResolvedValue({ ok: status >= 200 && status < 300, status, json: async () => body })
}

const DTO = {
  company: 'Brunos',
  latestVersion: 'v3',
  createdDate: '2026-10-30T10:00:00',
  status: 'IN_REVIEW',
  mappings: [{ id: 'MP-001', bronveld: 'A', doelveld: 'B', zekerheid: 90, opmerking: '' }],
}

describe('proposalService', () => {
  afterEach(() => {
    vi.unstubAllGlobals()
    vi.unstubAllEnvs()
    vi.useRealTimers()
  })

  describe('uploadProposalFile (TC-43-02)', () => {
    it('turns a 415 from Version Control into the Excel-only message', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(415))
      const pdf = new File(['%PDF'], 'document.pdf', { type: 'application/pdf' })

      // Act + Assert
      await expect(uploadProposalFile('brunos', 'v1', 'inbound', pdf)).rejects.toThrow(EXCEL_ONLY_MESSAGE)
    })

    it('recognises .xlsx files by magic bytes and OOXML header regardless of extension', async () => {
      const makeZip = (entry: string) => {
        const nameBytes = new TextEncoder().encode(entry)
        const buf = new Uint8Array(30 + nameBytes.length)
        buf.set([0x50, 0x4b, 0x03, 0x04], 0)
        buf[26] = nameBytes.length & 0xff
        buf[27] = (nameBytes.length >> 8) & 0xff
        buf.set(nameBytes, 30)
        return buf
      }
      const xlsxBytes = makeZip('xl/workbook.xml')
      expect(await isExcelFile(new File([xlsxBytes], 'a.xlsx'))).toBe(true)
      expect(await isExcelFile(new File([xlsxBytes], 'A.XLSX'))).toBe(true)
      expect(await isExcelFile(new File([xlsxBytes], 'proposal_no_ext'))).toBe(true)
      expect(await isExcelFile(new File(['%PDF-1.4'], 'a.xlsx'))).toBe(false)
      expect(await isExcelFile(new File([makeZip('word/document.xml')], 'a.xlsx'))).toBe(false)
      expect(await isExcelFile(new File([''], 'a.pdf'))).toBe(false)
    })
  })

  describe('getProposal', () => {
    it('calls the version-control API with the encoded company name', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, [DTO]))

      // Act
      await getProposal('Bruno & Co')

      // Assert
      expect(fetch).toHaveBeenCalledWith(`${VERSION_CONTROL_API}/proposals?company=Bruno%20%26%20Co`)
    })

    it.each([502, 503])('throws a "temporarily unreachable" error on status %i', async (status) => {
      // Arrange
      vi.stubGlobal('fetch', respond(status))

      // Act + Assert
      await expect(getProposal('brunos')).rejects.toThrow(
        `De bestanden zijn tijdelijk niet bereikbaar (status ${status})`,
      )
    })

    it.each([404, 500])('throws "geen mapping gevonden" on status %i', async (status) => {
      // Arrange
      vi.stubGlobal('fetch', respond(status))

      // Act + Assert
      await expect(getProposal('brunos')).rejects.toThrow(`geen mapping gevonden (status ${status})`)
    })

    it('returns a response that already has the Proposal shape unchanged', async () => {
      // Arrange
      const proposal = { klant: 'brunos', versie: 2, status: 'In review', geupload: '2026-10-30', mappings: [] }
      vi.stubGlobal('fetch', respond(200, proposal))

      // Act
      const result = await getProposal('brunos')

      // Assert
      expect(result).toEqual(proposal)
    })

    it('converts an overview item into a Proposal', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, [DTO]))

      // Act
      const result = await getProposal('brunos')

      // Assert
      expect(result).toEqual({
        klant: 'Brunos',
        versie: 3,
        status: 'In review',
        statusCode: 'IN_REVIEW',
        geupload: '2026-10-30T10:00:00',
        mappings: DTO.mappings,
      })
    })

    it('picks the item of the requested company, ignoring case', async () => {
      // Arrange
      const other = { ...DTO, company: 'Other', latestVersion: 'v1' }
      vi.stubGlobal('fetch', respond(200, [other, DTO]))

      // Act
      const result = await getProposal('BRUNOS')

      // Assert
      expect(result.klant).toBe('Brunos')
      expect(result.versie).toBe(3)
    })

    it('falls back to the first item when no company matches', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, [{ ...DTO, company: 'Other' }]))

      // Act
      const result = await getProposal('brunos')

      // Assert
      expect(result.klant).toBe('Other')
    })

    it('reads the items from a { proposals: [...] } response', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, { proposals: [DTO] }))

      // Act
      const result = await getProposal('brunos')

      // Assert
      expect(result.klant).toBe('Brunos')
    })

    it('accepts a single overview object', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, DTO))

      // Act
      const result = await getProposal('brunos')

      // Assert
      expect(result.versie).toBe(3)
    })

    it('throws "geen mapping gevonden (status 404)" when the list is empty', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, []))

      // Act + Assert
      await expect(getProposal('brunos')).rejects.toThrow('geen mapping gevonden (status 404)')
    })

    it('uses defaults when optional fields are missing', async () => {
      // Arrange
      vi.useFakeTimers()
      vi.setSystemTime(new Date('2026-11-12T08:00:00.000Z'))
      vi.stubGlobal('fetch', respond(200, [{ company: '', latestVersion: undefined }]))

      // Act
      const result = await getProposal('brunos')

      // Assert
      expect(result).toEqual({
        klant: 'brunos',
        versie: 1,
        status: 'Klaar om na te kijken',
        geupload: '2026-11-12T08:00:00.000Z',
        mappings: [],
      })
    })

    it('uses version 1 when the version is not a number', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, [{ ...DTO, latestVersion: 'abc' }]))

      // Act
      const result = await getProposal('brunos')

      // Assert
      expect(result.versie).toBe(1)
    })

    it('accepts a version without the "v" prefix', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, [{ ...DTO, latestVersion: '7' }]))

      // Act
      const result = await getProposal('brunos')

      // Assert
      expect(result.versie).toBe(7)
    })

    it('shows "Klaar om na te kijken" for every status other than IN_REVIEW', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, [{ ...DTO, status: 'DRAFT' }]))

      // Act
      const result = await getProposal('brunos')

      // Assert
      expect(result.status).toBe('Klaar om na te kijken')
    })
  })

  describe('review and conversion status (story IT2627T06-63)', () => {
    const FILE_DATA = { version: 'v1', companyname: 'nouryon', status: 'AI_CHECKING_REVIEW', rows: [] }

    it('TC-63-04 reads review_status and conversion_status from the file data', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, { ...FILE_DATA, review_status: 'SUCCEEDED', conversion_status: 'failed' }))

      // Act
      const proposal = await getProposal('nouryon', 'v1', 'inbound')

      // Assert
      expect(proposal.reviewStatus).toBe('SUCCEEDED')
      expect(proposal.conversionStatus).toBe('FAILED')
    })

    it('TC-63-01 uses NOT_RUN when the file data has no status', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, FILE_DATA))

      // Act
      const proposal = await getProposal('nouryon', 'v1', 'inbound')

      // Assert
      expect(proposal.reviewStatus).toBe('NOT_RUN')
      expect(proposal.conversionStatus).toBe('NOT_RUN')
    })
  })

  describe('getProposalFile', () => {
    it('requests the file of a company and version', async () => {
      // Arrange
      const file = { company: 'brunos', version: 'v1', filename: 'MProposal-brunos_V1.xlsx' }
      vi.stubGlobal('fetch', respond(200, file))

      // Act
      const result = await getProposalFile('brunos', 'v1', 'inbound')

      // Assert
      expect(result).toEqual(file)
      expect(fetch).toHaveBeenCalledWith(`${VERSION_CONTROL_API}/proposals/file?company=brunos&version=v1&proposalType=inbound`)
    })

    it('throws when the file cannot be fetched', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(404))

      // Act + Assert
      await expect(getProposalFile('brunos', 'v1', 'inbound')).rejects.toThrow('Bestand kon niet worden opgehaald (status 404)')
    })
  })

  describe('approveProposal', () => {
    it('sends a POST with the description to the converter', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, { status: 'AI_CHECKING_REVIEW' }))

      // Act
      await approveProposal('Brunos', 'v3', 'inbound', 'Eerste versie voor Brunos')

      // Assert
      expect(fetch).toHaveBeenCalledWith(
        `${CONVERTER_API}/approve?company=Brunos&version=v3&proposalType=inbound`,
        {
          method: 'POST',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ description: 'Eerste versie voor Brunos', override: false }),
        }
      )
    })

    it('IT2627T06-318 sends override true in the body when overriding', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, { status: 'ACCEPTED', overridden: true }))

      // Act
      await approveProposal('Brunos', 'v3', 'inbound', 'Bewust afgeweken', true)

      // Assert
      const [, options] = vi.mocked(fetch).mock.calls[0]!
      expect(JSON.parse(String(options?.body))).toEqual({ description: 'Bewust afgeweken', override: true })
    })

    it('IT2627T06-318 sends override false by default', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, { status: 'ACCEPTED' }))

      // Act
      await approveProposal('Brunos', 'v3', 'inbound', 'Ok')

      // Assert
      const [, options] = vi.mocked(fetch).mock.calls[0]!
      expect(JSON.parse(String(options?.body))).toEqual({ description: 'Ok', override: false })
    })

    it('throws the backend detail when the AI review is already running (409)', async () => {
      // Arrange
      const detail = 'De AI-controle is al bezig; dit voorstel kan niet opnieuw goedgekeurd worden'
      vi.stubGlobal('fetch', respond(409, { detail }))

      // Act + Assert
      await expect(approveProposal('Brunos', 'v3', 'inbound', 'Tweede')).rejects.toThrow(detail)
    })

    it('throws a generic error when the response has no usable detail', async () => {
      // Arrange: FastAPI validation errors (422) return a list instead of a string
      vi.stubGlobal('fetch', respond(422, { detail: [{ msg: 'field required' }] }))

      // Act + Assert
      await expect(approveProposal('Brunos', 'v3', 'inbound', 'Ok')).rejects.toThrow(
        'Voorstel kon niet worden goedgekeurd (status 422)'
      )
    })

    it('throws temporary unreachable error on 502 or 503', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(503))

      // Act + Assert
      await expect(approveProposal('Brunos', 'v3', 'inbound', 'Ok')).rejects.toThrow(
        'De bestanden zijn tijdelijk niet bereikbaar (status 503)'
      )
    })

    it('TC-63-04 shows the converter message when the conversion failed (502)', async () => {
      // Arrange
      const detail = 'De AI-controle is geslaagd, maar de omzetting naar een mapping package is mislukt.'
      vi.stubGlobal('fetch', respond(502, { detail }))

      // Act + Assert
      await expect(approveProposal('Brunos', 'v3', 'inbound', 'Ok')).rejects.toThrow(detail)
    })
  })

  describe('deleteProposal', () => {
    it('sends a DELETE request with deleteCheck in body', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(204))

      // Act
      await deleteProposal('vanroey', 'v2', 'inbound', 'vanroey')

      // Assert
      expect(fetch).toHaveBeenCalledWith(
        `${VERSION_CONTROL_API}/proposals?company=vanroey&version=v2&proposalType=inbound`,
        {
          method: 'DELETE',
          headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ deleteCheck: 'vanroey' }),
        }
      )
    })

    it('throws backend problem detail when 400 Bad Request', async () => {
      // Arrange
      const problemDetail = {
        title: 'Invalid Request Parameter',
        status: 400,
        detail: "Confirmation check failed: deleteCheck ('wrong') must match company name ('vanroey')",
      }
      vi.stubGlobal('fetch', respond(400, problemDetail))

      // Act + Assert
      await expect(deleteProposal('vanroey', 'v2', 'inbound', 'wrong')).rejects.toThrow(
        "Confirmation check failed: deleteCheck ('wrong') must match company name ('vanroey')"
      )
    })

    it('throws temporary unreachable error on 502 or 503', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(502))

      // Act + Assert
      await expect(deleteProposal('vanroey', 'v2', 'inbound', 'vanroey')).rejects.toThrow(
        'De bestanden zijn tijdelijk niet bereikbaar (status 502)'
      )
    })
  })

  // Story IT2627T06-155: start a failed AI review again
  describe('retryAiReview', () => {
    it('TC-155 posts company, version and proposalType to the converter', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, { status: 'ok', retried_count: 1 }))

      // Act
      await retryAiReview('brunos', 'v3', 'inbound')

      // Assert
      expect(fetch).toHaveBeenCalledWith(
        `${CONVERTER_API}/ai-retry?company=brunos&version=v3&proposalType=inbound`,
        { method: 'POST' },
      )
    })

    it('TC-155 throws a clear message when the server cannot be reached', async () => {
      // Arrange
      vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')))

      // Act + Assert
      await expect(retryAiReview('brunos', 'v3', 'inbound')).rejects.toThrow(
        'Opnieuw proberen mislukt: de server is niet bereikbaar.'
      )
    })

    it('TC-155 throws the backend detail on an error response', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(500, { detail: 'Storage niet bereikbaar' }))

      // Act + Assert
      await expect(retryAiReview('brunos', 'v3', 'inbound')).rejects.toThrow('Storage niet bereikbaar')
    })

    it('TC-155 throws a message with the status when the error has no detail', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(503, {}))

      // Act + Assert
      await expect(retryAiReview('brunos', 'v3', 'inbound')).rejects.toThrow('Opnieuw proberen mislukt (status 503).')
    })

    it('TC-155 throws when nothing was retried', async () => {
      // Arrange
      vi.stubGlobal('fetch', respond(200, { status: 'ok', retried_count: 0 }))

      // Act + Assert
      await expect(retryAiReview('brunos', 'v3', 'inbound')).rejects.toThrow(
        'Opnieuw proberen mislukt: het voorstel werd niet gevonden.'
      )
    })
  })

  describe('VERSION_CONTROL_API', () => {
    it('uses the default path without VITE_VERSION_CONTROL_API', () => {
      expect(VERSION_CONTROL_API).toBe('/api/version-control')
    })

    it('uses VITE_VERSION_CONTROL_API when it is set', async () => {
      // Arrange
      vi.stubEnv('VITE_VERSION_CONTROL_API', 'http://version-control:8085')
      vi.resetModules()

      // Act
      const service = await import('../../services/proposalService')

      // Assert
      expect(service.VERSION_CONTROL_API).toBe('http://version-control:8085')
    })
  })
})
