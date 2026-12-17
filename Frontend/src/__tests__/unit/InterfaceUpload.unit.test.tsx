import { fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'
import InterfaceUpload from '../../components/InterfaceUpload'
import { useHomeStore } from '../../stores/homeStore'

function xmlFile(name = 'order.xml') {
  return new File(['<Order/>'], name, { type: 'text/xml' })
}

type UploadMock = (customerName: string, proposalType: string, files: File[]) => Promise<boolean>

function renderUpload(uploadInterface: UploadMock = vi.fn().mockResolvedValue(true)) {
  // Only pass onUpload when the test gives one (exactOptionalPropertyTypes)
  useHomeStore.setState({ uploadInterface, uploadError: null })
  render(<InterfaceUpload />)
  return {
    customer: screen.getByLabelText('Klantnaam'),
    fileInput: screen.getByTestId('file-input') as HTMLInputElement,
    uploadButton: screen.getByRole('button', { name: 'Uploaden' }),
  }
}

function chooseFiles(input: HTMLInputElement, files: File[]) {
  fireEvent.change(input, { target: { files } })
}

describe('InterfaceUpload', () => {
  it('asks for a customer name when it is empty', async () => {
    // Arrange
    const upload = vi.fn()
    const { fileInput, uploadButton } = renderUpload(upload)
    chooseFiles(fileInput, [xmlFile()])

    // Act
    await userEvent.click(uploadButton)

    // Assert
    expect(screen.getByRole('alert')).toHaveTextContent('Vul eerst een klant in.')
    expect(upload).not.toHaveBeenCalled()
  })

  it('treats a name with only spaces as empty', async () => {
    // Arrange
    const { customer, uploadButton } = renderUpload(vi.fn())
    await userEvent.type(customer, '   ')
    await userEvent.selectOptions(screen.getByLabelText('Type'), 'Inbound')

    // Act
    await userEvent.click(uploadButton)

    // Assert
    expect(screen.getByRole('alert')).toHaveTextContent('Vul eerst een klant in.')
  })

  it('asks for a file when none is chosen', async () => {
    // Arrange
    const upload = vi.fn()
    const { customer, uploadButton } = renderUpload(upload)
    await userEvent.type(customer, 'Brunos')
    await userEvent.selectOptions(screen.getByLabelText('Type'), 'Inbound')

    // Act
    await userEvent.click(uploadButton)

    // Assert
    expect(screen.getByRole('alert')).toHaveTextContent('kies eerst een XML-bestand')
    expect(upload).not.toHaveBeenCalled()
  })

  it('refuses the upload when one of the files is not XML', async () => {
    // Arrange
    const upload = vi.fn()
    const { customer, fileInput, uploadButton } = renderUpload(upload)
    await userEvent.type(customer, 'Brunos')
    await userEvent.selectOptions(screen.getByLabelText('Type'), 'Inbound')
    chooseFiles(fileInput, [xmlFile(), new File(['x'], 'notes.txt', { type: 'text/plain' })])

    // Act
    await userEvent.click(uploadButton)

    // Assert
    expect(await screen.findByRole('alert')).toHaveTextContent('dit is geen XML-bestand')
    expect(upload).not.toHaveBeenCalled()
  })

  it('accepts files with an upper-case .XML extension', async () => {
    // Arrange
    const upload = vi.fn().mockResolvedValue(true)
    const { customer, fileInput, uploadButton } = renderUpload(upload)
    await userEvent.type(customer, 'Brunos')
    await userEvent.selectOptions(screen.getByLabelText('Type'), 'Inbound')
    chooseFiles(fileInput, [xmlFile('ORDER.XML')])

    // Act
    await userEvent.click(uploadButton)

    // Assert
    await waitFor(() => expect(upload).toHaveBeenCalledTimes(1))
  })

  it('accepts a valid XML file without a .xml extension based on its header', async () => {
    const upload = vi.fn().mockResolvedValue(true)
    const { customer, fileInput, uploadButton } = renderUpload(upload)
    await userEvent.type(customer, 'Brunos')
    await userEvent.selectOptions(screen.getByLabelText('Type'), 'Inbound')
    chooseFiles(fileInput, [new File(['<?xml version="1.0"?><Order/>'], 'order_payload.dat')])

    await userEvent.click(uploadButton)

    await waitFor(() => expect(upload).toHaveBeenCalledTimes(1))
  })

  it('refuses a spoofed .xml file whose bytes are not XML', async () => {
    const upload = vi.fn()
    const { customer, fileInput, uploadButton } = renderUpload(upload)
    await userEvent.type(customer, 'Brunos')
    await userEvent.selectOptions(screen.getByLabelText('Type'), 'Inbound')
    chooseFiles(fileInput, [new File(['%PDF-1.4 fake pdf'], 'spoofed.xml', { type: 'text/xml' })])

    await userEvent.click(uploadButton)

    expect(await screen.findByRole('alert')).toHaveTextContent('dit is geen XML-bestand')
    expect(upload).not.toHaveBeenCalled()
  })

  it('sends the trimmed customer name and all files, then shows the success message', async () => {
    // Arrange
    const upload = vi.fn().mockResolvedValue(true)
    const { customer, fileInput, uploadButton } = renderUpload(upload)
    const files = [xmlFile('a.xml'), xmlFile('b.xml')]
    await userEvent.type(customer, '  Brunos  ')
    await userEvent.selectOptions(screen.getByLabelText('Type'), 'Inbound')
    chooseFiles(fileInput, files)

    // Act
    await userEvent.click(uploadButton)

    // Assert
    expect(upload).toHaveBeenCalledWith('Brunos', 'Inbound', files)
    expect(await screen.findByRole('status')).toHaveTextContent(
      'Upload gelukt. De AI is bezig met een mapping proposal voor Brunos.',
    )
    expect(screen.queryByText('a.xml')).not.toBeInTheDocument()
  })

  it('shows the server message when the upload fails', async () => {
    // Arrange
    const upload = vi.fn(async () => {
      useHomeStore.setState({ uploadError: 'Upload mislukt: de server is niet bereikbaar.' })
      return false
    })
    const { customer, fileInput, uploadButton } = renderUpload(upload)
    await userEvent.type(customer, 'Brunos')
    await userEvent.selectOptions(screen.getByLabelText('Type'), 'Inbound')
    chooseFiles(fileInput, [xmlFile()])

    // Act
    await userEvent.click(uploadButton)

    // Assert
    expect(await screen.findByRole('alert')).toHaveTextContent('Upload mislukt: de server is niet bereikbaar.')
    expect(screen.queryByRole('status')).not.toBeInTheDocument()
    expect(screen.getByText('order.xml')).toBeInTheDocument()
  })

  it('adds files chosen one after another to the list', () => {
    // Arrange
    const { fileInput } = renderUpload()

    // Act
    chooseFiles(fileInput, [xmlFile('a.xml')])
    chooseFiles(fileInput, [xmlFile('b.xml')])

    // Assert
    expect(screen.getByText('a.xml')).toBeInTheDocument()
    expect(screen.getByText('b.xml')).toBeInTheDocument()
  })

  it('ignores an empty file selection', () => {
    // Arrange
    const { fileInput } = renderUpload()

    // Act
    chooseFiles(fileInput, [])

    // Assert
    expect(screen.queryByRole('list')).not.toBeInTheDocument()
  })

  it('removes a chosen file with its remove button', async () => {
    // Arrange
    const { fileInput } = renderUpload()
    chooseFiles(fileInput, [xmlFile('a.xml'), xmlFile('b.xml')])

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Verwijder a.xml' }))

    // Assert
    expect(screen.queryByText('a.xml')).not.toBeInTheDocument()
    expect(screen.getByText('b.xml')).toBeInTheDocument()
  })

  it('adds dropped files to the list', () => {
    // Arrange
    renderUpload()
    const dropZone = screen.getByText('Sleep XML-bestanden hierheen').parentElement as HTMLElement

    // Act
    fireEvent.dragOver(dropZone)
    fireEvent.drop(dropZone, { dataTransfer: { files: [xmlFile('dropped.xml')] } })

    // Assert
    expect(screen.getByText('dropped.xml')).toBeInTheDocument()
  })

  it('opens the file picker with "Bestanden kiezen"', async () => {
    // Arrange
    const { fileInput } = renderUpload()
    const click = vi.spyOn(fileInput, 'click')

    // Act
    await userEvent.click(screen.getByRole('button', { name: 'Bestanden kiezen' }))

    // Assert
    expect(click).toHaveBeenCalled()
  })

  it('hides the error again when the customer name is changed', async () => {
    // Arrange
    const { customer, uploadButton } = renderUpload()
    await userEvent.click(uploadButton)
    expect(screen.getByRole('alert')).toBeInTheDocument()

    // Act
    await userEvent.type(customer, 'B')

    // Assert
    await waitFor(() => expect(screen.queryByRole('alert')).not.toBeInTheDocument())
  })

  it('hides the success message when new files are chosen', async () => {
    // Arrange
    const { customer, fileInput, uploadButton } = renderUpload(vi.fn().mockResolvedValue(true))
    await userEvent.type(customer, 'Brunos')
    await userEvent.selectOptions(screen.getByLabelText('Type'), 'Inbound')
    chooseFiles(fileInput, [xmlFile()])
    await userEvent.click(uploadButton)
    expect(await screen.findByRole('status')).toBeInTheDocument()

    // Act
    chooseFiles(fileInput, [xmlFile('next.xml')])

    // Assert
    expect(screen.queryByRole('status')).not.toBeInTheDocument()
  })

  it('sends the proposal type with the upload', async () => {
    // Arrange
    const upload = vi.fn().mockResolvedValue(true)
    const { customer, fileInput, uploadButton } = renderUpload(upload)
    const files = [xmlFile()]
    await userEvent.type(customer, 'Brunos')
    await userEvent.selectOptions(screen.getByLabelText('Type'), 'Inbound')
    chooseFiles(fileInput, files)

    // Act
    await userEvent.click(uploadButton)

    // Assert
    expect(upload).toHaveBeenCalledWith('Brunos', 'Inbound', files)
  })

  it('renders the Type dropdown with Inbound and Outbound options', () => {
    renderUpload(vi.fn())
    const select = screen.getByLabelText('Type') as HTMLSelectElement
    expect(select.tagName).toBe('SELECT')
    const options = Array.from(select.options).map((opt) => opt.value)
    expect(options).toEqual(['', 'Inbound', 'Outbound'])
  })

  it('shows an error and sends nothing when the type is empty', async () => {
    // Arrange
    const upload = vi.fn().mockResolvedValue(true)
    const { customer, fileInput, uploadButton } = renderUpload(upload)
    await userEvent.type(customer, 'Brunos')
    chooseFiles(fileInput, [xmlFile()])

    // Act
    await userEvent.click(uploadButton)

    // Assert
    expect(await screen.findByRole('alert')).toHaveTextContent('Upload mislukt: vul eerst een type in.')
    expect(upload).not.toHaveBeenCalled()
  })
})
