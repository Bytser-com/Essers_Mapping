import { describe, expect, it } from 'vitest'
import { isExcelFile, isXlsxBytes, isXmlBytes, isXmlFile } from '../../services/fileType'

/** Builds a minimal ZIP local file header containing the given entry filename. */
function buildMinimalZipWithEntry(entryName: string): Uint8Array<ArrayBuffer> {
  const nameBytes = new TextEncoder().encode(entryName)
  const header = new Uint8Array(30 + nameBytes.length)
  // PK\x03\x04 local file header signature
  header[0] = 0x50
  header[1] = 0x4b
  header[2] = 0x03
  header[3] = 0x04
  // filename length (uint16 LE at offset 26)
  header[26] = nameBytes.length & 0xff
  header[27] = (nameBytes.length >> 8) & 0xff
  header.set(nameBytes, 30)
  return header
}

describe('fileType magic-byte detection', () => {
  describe('XML detection', () => {
    it('accepts XML headers regardless of filename extension', async () => {
      const noExt = new File(['<?xml version="1.0"?><Order/>'], 'order_payload', { type: 'application/octet-stream' })
      const datExt = new File(['  \n<ns:Order/>'], 'order.dat', { type: 'application/octet-stream' })
      const bomXml = new File([new Uint8Array([0xef, 0xbb, 0xbf, ...new TextEncoder().encode('<Order/>')])], 'bom.txt')

      expect(await isXmlFile(noExt)).toBe(true)
      expect(await isXmlFile(datExt)).toBe(true)
      expect(await isXmlFile(bomXml)).toBe(true)
    })

    it('accepts UTF-16 BOM XML payloads', () => {
      const text = '<?xml version="1.0"?><Order/>'
      const utf16le = new Uint8Array(2 + text.length * 2)
      utf16le[0] = 0xff
      utf16le[1] = 0xfe
      for (let i = 0; i < text.length; i++) {
        utf16le[2 + i * 2] = text.charCodeAt(i)
        utf16le[2 + i * 2 + 1] = 0
      }
      expect(isXmlBytes(utf16le)).toBe(true)
    })

    it('rejects non-XML files even when renamed to .xml', async () => {
      const spoofedPdf = new File(['%PDF-1.4 fake pdf'], 'spoofed.xml', { type: 'text/xml' })
      const spoofedZip = new File([new Uint8Array([0x50, 0x4b, 0x03, 0x04])], 'spoofed.xml')
      const spoofedHtml = new File(['<!DOCTYPE html><html></html>'], 'page.xml')
      const spoofedText = new File(['plain text'], 'notes.xml')
      const empty = new File([''], 'empty.xml')

      expect(await isXmlFile(spoofedPdf)).toBe(false)
      expect(await isXmlFile(spoofedZip)).toBe(false)
      expect(await isXmlFile(spoofedHtml)).toBe(false)
      expect(await isXmlFile(spoofedText)).toBe(false)
      expect(await isXmlFile(empty)).toBe(false)
    })
  })

  describe('Excel (.xlsx) detection', () => {
    it('accepts valid XLSX magic bytes + xl/workbook.xml regardless of extension', async () => {
      const xlsxBytes = buildMinimalZipWithEntry('xl/workbook.xml')
      expect(isXlsxBytes(xlsxBytes)).toBe(true)

      const noExt = new File([xlsxBytes], 'proposal_payload')
      const binExt = new File([xlsxBytes], 'proposal.bin')
      expect(await isExcelFile(noExt)).toBe(true)
      expect(await isExcelFile(binExt)).toBe(true)
    })

    it('rejects plain ZIP, DOCX, PDF, and plain text even when named .xlsx', async () => {
      const plainZip = new File([buildMinimalZipWithEntry('notes.txt')], 'archive.xlsx')
      const docx = new File([buildMinimalZipWithEntry('word/document.xml')], 'doc.xlsx')
      const pdf = new File(['%PDF-1.4'], 'fake.xlsx')
      const text = new File(['not excel'], 'fake.xlsx')
      const truncatedPk = new File([new Uint8Array([0x50, 0x4b, 0x03, 0x04])], 'fake.xlsx')

      expect(await isExcelFile(plainZip)).toBe(false)
      expect(await isExcelFile(docx)).toBe(false)
      expect(await isExcelFile(pdf)).toBe(false)
      expect(await isExcelFile(text)).toBe(false)
      expect(await isExcelFile(truncatedPk)).toBe(false)
    })
    it('detects large (>128 KB) XLSX files via head magic + tail central directory without reading the middle', async () => {
      const headZip = buildMinimalZipWithEntry('[Content_Types].xml')
      const padding = new Uint8Array(150 * 1024)
      const entryName = new TextEncoder().encode('xl/workbook.xml')
      const centralDir = new Uint8Array(46 + entryName.length)
      centralDir[0] = 0x50
      centralDir[1] = 0x4b
      centralDir[2] = 0x01
      centralDir[3] = 0x02
      centralDir[28] = entryName.length & 0xff
      centralDir[29] = (entryName.length >> 8) & 0xff
      centralDir.set(entryName, 46)

      const largeXlsx = new File([headZip, padding, centralDir], 'large_workbook')
      const largePlainZip = new File([headZip, padding], 'large_archive.xlsx')

      expect(await isExcelFile(largeXlsx)).toBe(true)
      expect(await isExcelFile(largePlainZip)).toBe(false)
    })
  })
})
