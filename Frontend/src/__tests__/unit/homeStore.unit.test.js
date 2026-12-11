import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useHomeStore } from '../../stores/homeStore'
import { fetchProposals } from '../../services/proposalOverviewService'
import { retryProposalGeneration, uploadInterface } from '../../services/uploadService'
import { retryAiReview } from '../../services/proposalService'

vi.mock('../../services/uploadService')
vi.mock('../../services/proposalOverviewService')
vi.mock('../../services/proposalService')

const LIST = { total: 0, proposals: [] }

describe('homeStore', () => {
    beforeEach(() => {
        useHomeStore.setState({ proposalList: null, loading: false, error: null, uploadError: null, waitUntil: 0 })
        vi.clearAllMocks()
    })

    it('fetchProposals stores the list', async () => {
        // Arrange
        fetchProposals.mockResolvedValue(LIST)

        // Act
        await useHomeStore.getState().fetchProposals()

        // Assert
        const state = useHomeStore.getState()
        expect(state.proposalList).toEqual(LIST)
        expect(state.loading).toBe(false)
    })

    it('sets loading while fetching', async () => {
        // Arrange
        fetchProposals.mockResolvedValue(LIST)

        // Act
        const promise = useHomeStore.getState().fetchProposals()

        // Assert
        const state = useHomeStore.getState()
        expect(state.loading).toBe(true)

        await promise
    })

    it('stores the error when fetching fails', async () => {
        // Arrange
        fetchProposals.mockRejectedValue(new Error('geen mappings gevonden'))

        // Act
        await useHomeStore.getState().fetchProposals()

        // Assert
        const state = useHomeStore.getState()
        expect(state.proposalList).toBeNull()
        expect(state.loading).toBe(false)
        expect(state.error).toBe('geen mappings gevonden')
    })

    it('keeps the list and shows no error when a refresh fails', async () => {
        // Arrange
        useHomeStore.setState({ proposalList: LIST })
        fetchProposals.mockRejectedValue(new Error('down'))

        // Act
        await useHomeStore.getState().fetchProposals(true)

        // Assert
        const state = useHomeStore.getState()
        expect(state.proposalList).toEqual(LIST)
        expect(state.error).toBeNull()
    })

    it('does not set loading when refreshing quietly', async () => {
        // Arrange
        fetchProposals.mockResolvedValue(LIST)

        // Act
        const promise = useHomeStore.getState().fetchProposals(true)

        // Assert
        const state = useHomeStore.getState()
        expect(state.loading).toBe(false)

        await promise
    })

    it('uploads the xmls and returns true', async () => {
        // Arrange
        uploadInterface.mockResolvedValue(undefined)
        fetchProposals.mockResolvedValue(LIST)
        const files = [new File(['<Order/>'], 'order.xml')]

        // Act
        const result = await useHomeStore.getState().uploadInterface('Brunos', 'markdown', files)

        // Assert
        expect(uploadInterface).toHaveBeenCalledWith('Brunos', 'markdown', files)
        expect(result).toBe(true)
    })

    it('list is reloaded after uploading', async () => {
        // Arrange
        uploadInterface.mockResolvedValue(undefined)
        fetchProposals.mockResolvedValue(LIST)
        const files = [new File(['<Order/>'], 'order.xml')]

        // Act
        await useHomeStore.getState().uploadInterface('Brunos', 'markdown', files)

        // Assert
        expect(useHomeStore.getState().waitUntil).toBeGreaterThan(Date.now())
        expect(fetchProposals).toHaveBeenCalledTimes(1)
    })

    it('stores the error when uploading fails', async () => {
        // Arrange
        uploadInterface.mockRejectedValue(new Error('Upload mislukt: dit is geen XML-bestand.'))

        // Act
        const result = await useHomeStore.getState().uploadInterface('Brunos', 'markdown', [])

        // Assert
        expect(result).toBe(false)
        expect(useHomeStore.getState().uploadError).toBe('Upload mislukt: dit is geen XML-bestand.')
        expect(fetchProposals).not.toHaveBeenCalled()
    })

    it('does not set loading when refreshing quietly', async () => {
        // Arrange
        uploadInterface.mockRejectedValue('broken')

        // Act
        const result = await useHomeStore.getState().uploadInterface('wrong', 'wrong', [])

        // Assert
        expect(result).toBe(false)
        expect(useHomeStore.getState().uploadError).toBe('Upload mislukt.')
        expect(fetchProposals).not.toHaveBeenCalled()
    })
})

// Story IT2627T06-155: retry a failed AI run from the overview
describe('homeStore retryProposal', () => {
    beforeEach(() => {
        useHomeStore.setState({ proposalList: LIST, loading: false, error: null, retryingIds: new Set(), retryError: null })
        vi.clearAllMocks()
        fetchProposals.mockResolvedValue(LIST)
    })

    it('TC-155 retries a failed generation via the proposal service', async () => {
        // Arrange
        retryProposalGeneration.mockResolvedValue(undefined)

        // Act
        const result = await useHomeStore.getState().retryProposal('ostavel/v2/inbound', 'proposal', 2, 'inbound')

        // Assert
        expect(result).toBe(true)
        expect(retryProposalGeneration).toHaveBeenCalledWith('ostavel', 2, 'inbound')
        expect(retryAiReview).not.toHaveBeenCalled()
    })

    it('TC-155 retries a failed AI review via the converter with the version folder', async () => {
        // Arrange
        retryAiReview.mockResolvedValue(undefined)

        // Act
        const result = await useHomeStore.getState().retryProposal('brunos/v3/outbound', 'converter', 3, 'outbound')

        // Assert
        expect(result).toBe(true)
        expect(retryAiReview).toHaveBeenCalledWith('brunos', 'v3', 'outbound')
        expect(retryProposalGeneration).not.toHaveBeenCalled()
    })

    it('TC-155 marks the proposal as retrying while the request runs', async () => {
        // Arrange
        let finish
        retryProposalGeneration.mockReturnValue(new Promise((resolve) => { finish = resolve }))

        // Act
        const promise = useHomeStore.getState().retryProposal('ostavel/v1/inbound', 'proposal', 1, 'inbound')

        // Assert
        expect(useHomeStore.getState().retryingIds.has('ostavel/v1/inbound')).toBe(true)
        finish()
        await promise
        expect(useHomeStore.getState().retryingIds.has('ostavel/v1/inbound')).toBe(false)
    })

    it('TC-155 refreshes the list quietly after a successful retry', async () => {
        // Arrange
        retryProposalGeneration.mockResolvedValue(undefined)

        // Act
        await useHomeStore.getState().retryProposal('ostavel/v1/inbound', 'proposal', 1, 'inbound')

        // Assert
        expect(fetchProposals).toHaveBeenCalledTimes(1)
        expect(useHomeStore.getState().loading).toBe(false)
        expect(useHomeStore.getState().proposalList).toEqual(LIST)
    })

    it('TC-155 clears an old retry error when a new retry starts', async () => {
        // Arrange
        useHomeStore.setState({ retryError: 'oude fout' })
        retryAiReview.mockResolvedValue(undefined)

        // Act
        await useHomeStore.getState().retryProposal('brunos/v1/inbound', 'converter', 1, 'inbound')

        // Assert
        expect(useHomeStore.getState().retryError).toBeNull()
    })

    it('TC-155 stores the error, returns false and does not refresh when the retry fails', async () => {
        // Arrange
        retryAiReview.mockRejectedValue(new Error('Opnieuw proberen mislukt: het voorstel werd niet gevonden.'))

        // Act
        const result = await useHomeStore.getState().retryProposal('brunos/v1/inbound', 'converter', 1, 'inbound')

        // Assert
        const state = useHomeStore.getState()
        expect(result).toBe(false)
        expect(state.retryError).toBe('Opnieuw proberen mislukt: het voorstel werd niet gevonden.')
        expect(state.retryingIds.has('brunos/v1/inbound')).toBe(false)
        expect(fetchProposals).not.toHaveBeenCalled()
    })

    it('TC-155 uses a generic message when the error is not an Error', async () => {
        // Arrange
        retryProposalGeneration.mockRejectedValue('broken')

        // Act
        const result = await useHomeStore.getState().retryProposal('ostavel/v1/inbound', 'proposal', 1, 'inbound')

        // Assert
        expect(result).toBe(false)
        expect(useHomeStore.getState().retryError).toBe('Onbekende fout')
    })

    it('TC-155 only removes its own id from retryingIds', async () => {
        // Arrange
        useHomeStore.setState({ retryingIds: new Set(['other/v1/inbound']) })
        retryProposalGeneration.mockResolvedValue(undefined)

        // Act
        await useHomeStore.getState().retryProposal('ostavel/v1/inbound', 'proposal', 1, 'inbound')

        // Assert
        expect([...useHomeStore.getState().retryingIds]).toEqual(['other/v1/inbound'])
    })
})

