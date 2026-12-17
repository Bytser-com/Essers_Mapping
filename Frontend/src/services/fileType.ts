// Magic-byte / file-header detection for uploaded files.
// File types are identified from their leading bytes and container headers rather than
// trusting filename extensions.

const HEADER_READ_BYTES = 1024
const XLSX_WINDOW_BYTES = 64 * 1024

const ZIP_LOCAL_MAGIC = [0x50, 0x4b, 0x03, 0x04] as const
const ZIP_EMPTY_MAGIC = [0x50, 0x4b, 0x05, 0x06] as const
const ZIP_SPANNED_MAGIC = [0x50, 0x4b, 0x07, 0x08] as const
const OLE2_MAGIC = [0xd0, 0xcf, 0x11, 0xe0, 0xa1, 0xb1, 0x1a, 0xe1] as const
const PDF_MAGIC = [0x25, 0x50, 0x44, 0x46, 0x2d] as const // %PDF-
const PNG_MAGIC = [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a] as const
const JPEG_MAGIC = [0xff, 0xd8, 0xff] as const
const GIF87_MAGIC = [0x47, 0x49, 0x46, 0x38, 0x37, 0x61] as const
const GIF89_MAGIC = [0x47, 0x49, 0x46, 0x38, 0x39, 0x61] as const
const GZIP_MAGIC = [0x1f, 0x8b] as const
const ELF_MAGIC = [0x7f, 0x45, 0x4c, 0x46] as const

const BINARY_SIGNATURES: ReadonlyArray<readonly number[]> = [
  ZIP_LOCAL_MAGIC,
  ZIP_EMPTY_MAGIC,
  ZIP_SPANNED_MAGIC,
  OLE2_MAGIC,
  PDF_MAGIC,
  PNG_MAGIC,
  JPEG_MAGIC,
  GIF87_MAGIC,
  GIF89_MAGIC,
  GZIP_MAGIC,
  ELF_MAGIC,
]

function startsWithBytes(data: Uint8Array, prefix: readonly number[]): boolean {
  if (data.length < prefix.length) return false
  for (let i = 0; i < prefix.length; i++) {
    if (data[i] !== prefix[i]) return false
  }
  return true
}

async function readBlobSlice(file: Blob, start: number, end?: number): Promise<Uint8Array> {
  const slice = start === 0 && end === undefined ? file : file.slice(start, end)
  if (typeof slice.arrayBuffer === 'function') {
    return new Uint8Array(await slice.arrayBuffer())
  }
  return new Promise<Uint8Array>((resolve, reject) => {
    const reader = new FileReader()
    reader.onload = () => {
      if (reader.result instanceof ArrayBuffer) {
        resolve(new Uint8Array(reader.result))
      } else {
        resolve(new Uint8Array(0))
      }
    }
    reader.onerror = () => reject(reader.error ?? new Error('Failed to read file bytes'))
    reader.readAsArrayBuffer(slice)
  })
}

export async function readFileBytes(file: Blob, maxBytes?: number): Promise<Uint8Array> {
  return readBlobSlice(file, 0, maxBytes)
}

function decodeUtf16(bytes: Uint8Array, littleEndian: boolean): string {
  const len = bytes.length - (bytes.length % 2)
  let out = ''
  for (let i = 0; i < len; i += 2) {
    const b0 = bytes[i] ?? 0
    const b1 = bytes[i + 1] ?? 0
    const code = littleEndian ? b0 | (b1 << 8) : (b0 << 8) | b1
    out += String.fromCharCode(code)
  }
  return out
}

function decodeHeaderText(bytes: Uint8Array): string | null {
  const sample = bytes.subarray(0, Math.min(bytes.length, HEADER_READ_BYTES))
  if (sample.length === 0) return null

  // UTF-32 BOMs
  if (sample.length >= 4 && sample[0] === 0x00 && sample[1] === 0x00 && sample[2] === 0xfe && sample[3] === 0xff) {
    let out = ''
    for (let i = 4; i + 3 < sample.length; i += 4) {
      const cp = (((sample[i] ?? 0) << 24) | ((sample[i + 1] ?? 0) << 16) | ((sample[i + 2] ?? 0) << 8) | (sample[i + 3] ?? 0)) >>> 0
      if (cp > 0x10ffff) return null
      out += String.fromCodePoint(cp)
    }
    return out
  }
  if (sample.length >= 4 && sample[0] === 0xff && sample[1] === 0xfe && sample[2] === 0x00 && sample[3] === 0x00) {
    let out = ''
    for (let i = 4; i + 3 < sample.length; i += 4) {
      const cp = (((sample[i + 3] ?? 0) << 24) | ((sample[i + 2] ?? 0) << 16) | ((sample[i + 1] ?? 0) << 8) | (sample[i] ?? 0)) >>> 0
      if (cp > 0x10ffff) return null
      out += String.fromCodePoint(cp)
    }
    return out
  }
  // UTF-16 BOMs
  if (sample.length >= 2 && sample[0] === 0xfe && sample[1] === 0xff) {
    return decodeUtf16(sample.subarray(2), false)
  }
  if (sample.length >= 2 && sample[0] === 0xff && sample[1] === 0xfe) {
    return decodeUtf16(sample.subarray(2), true)
  }

  let body = sample
  // UTF-8 BOM
  if (body.length >= 3 && body[0] === 0xef && body[1] === 0xbb && body[2] === 0xbf) {
    body = body.subarray(3)
  }
  // UTF-16 without BOM starting with '<'
  if (body.length >= 2 && body[0] === 0x00 && body[1] === 0x3c) {
    return decodeUtf16(body, false)
  }
  if (body.length >= 2 && body[0] === 0x3c && body[1] === 0x00) {
    return decodeUtf16(body, true)
  }

  // Reject binary NUL bytes in UTF-8 mode
  for (let i = 0; i < body.length; i++) {
    if (body[i] === 0x00) return null
  }

  const decoder = new TextDecoder('utf-8', { fatal: true })
  for (let trim = 0; trim < 4 && body.length - trim >= 0; trim++) {
    try {
      return decoder.decode(body.subarray(0, body.length - trim))
    } catch {
      // Retry without trailing truncated multi-byte UTF-8 sequence
    }
  }
  return null
}

function isHtmlStart(stripped: string): boolean {
  return /^<(?:!doctype\s+html|html(?=[\s>/]|$))/i.test(stripped)
}

function isXmlDeclaration(stripped: string): boolean {
  return /^<\?xml(?=[\s?])/i.test(stripped)
}

function isXmlTagStart(stripped: string): boolean {
  return /^<[A-Za-z_:]/.test(stripped)
}

/** True when raw bytes have an XML file header / magic signature. */
export function isXmlBytes(bytes: Uint8Array): boolean {
  if (bytes.length === 0) return false
  for (const sig of BINARY_SIGNATURES) {
    if (startsWithBytes(bytes, sig)) return false
  }

  const text = decodeHeaderText(bytes)
  if (text === null) return false

  const stripped = text.replace(/^[ \t\r\n]+/, '')
  if (!stripped) return false
  if (isHtmlStart(stripped)) return false
  if (isXmlDeclaration(stripped)) return true

  if (stripped.startsWith('<!--')) {
    let rest = stripped
    while (rest.startsWith('<!--')) {
      const end = rest.indexOf('-->')
      if (end === -1) return true
      rest = rest.slice(end + 3).replace(/^[ \t\r\n]+/, '')
    }
    return !rest || isXmlDeclaration(rest) || (isXmlTagStart(rest) && !isHtmlStart(rest))
  }

  return isXmlTagStart(stripped)
}

/** True when the file's leading bytes / header identify it as XML. */
export async function isXmlFile(file: File): Promise<boolean> {
  const header = await readFileBytes(file, HEADER_READ_BYTES)
  return isXmlBytes(header)
}

function containsXlZipEntry(bytes: Uint8Array): boolean {
  const decoder = new TextDecoder('utf-8', { fatal: false })
  // Scan ZIP local file headers (PK\x03\x04) and central directory headers (PK\x01\x02) for xl/ entries.
  for (let i = 0; i + 30 <= bytes.length; i++) {
    if (bytes[i] !== 0x50 || bytes[i + 1] !== 0x4b) continue

    // Local file header: PK\x03\x04, filename length at +26, filename starts at +30
    if (bytes[i + 2] === 0x03 && bytes[i + 3] === 0x04) {
      const nameLen = (bytes[i + 26] ?? 0) | ((bytes[i + 27] ?? 0) << 8)
      if (nameLen > 0 && i + 30 + nameLen <= bytes.length) {
        const name = decoder.decode(bytes.subarray(i + 30, i + 30 + nameLen)).toLowerCase()
        if (name === 'xl/workbook.xml' || name.startsWith('xl/')) {
          return true
        }
      }
    }

    // Central directory header: PK\x01\x02, filename length at +28, filename starts at +46
    if (bytes[i + 2] === 0x01 && bytes[i + 3] === 0x02 && i + 46 <= bytes.length) {
      const nameLen = (bytes[i + 28] ?? 0) | ((bytes[i + 29] ?? 0) << 8)
      if (nameLen > 0 && i + 46 + nameLen <= bytes.length) {
        const name = decoder.decode(bytes.subarray(i + 46, i + 46 + nameLen)).toLowerCase()
        if (name === 'xl/workbook.xml' || name.startsWith('xl/')) {
          return true
        }
      }
    }
  }

  return false
}

/**
 * True when raw bytes start with the ZIP local file header (PK\x03\x04) and contain OOXML
 * Excel workbook entries (e.g. xl/workbook.xml or xl/), distinguishing .xlsx from plain ZIP,
 * .docx, or .pptx files.
 */
export function isXlsxBytes(bytes: Uint8Array): boolean {
  if (!startsWithBytes(bytes, ZIP_LOCAL_MAGIC)) return false
  return containsXlZipEntry(bytes)
}

/**
 * True when the file's magic bytes and OOXML container headers identify it as an .xlsx workbook.
 * For large workbooks (> 128 KB), only the leading 64 KB (local headers) and trailing 64 KB
 * (ZIP central directory) are read so the browser never buffers or scans multi-megabyte files.
 */
export async function isExcelFile(file: File): Promise<boolean> {
  if (file.size <= XLSX_WINDOW_BYTES * 2) {
    const bytes = await readFileBytes(file)
    return isXlsxBytes(bytes)
  }

  const head = await readBlobSlice(file, 0, XLSX_WINDOW_BYTES)
  if (!startsWithBytes(head, ZIP_LOCAL_MAGIC)) return false
  if (containsXlZipEntry(head)) return true

  const tail = await readBlobSlice(file, file.size - XLSX_WINDOW_BYTES, file.size)
  return containsXlZipEntry(tail)
}
