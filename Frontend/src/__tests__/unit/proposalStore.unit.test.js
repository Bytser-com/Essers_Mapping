import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useProposalStore } from '../../stores/proposalStore'
import { getProposal, deleteProposal, approveProposal } from '../../services/proposalService'

vi.mock('../../services/proposalService')

const PROPOSAL = {
    klant: 'brunos',
    versie: 1,
    proposalType: 'inbound',
    status: 'Klaar om na te kijken',
    geupload: '2026-10-30T10:00:00',
    mappings: [],
}

describe('proposalStore', () => {
    beforeEach(() => {
        useProposalStore.setState({ proposal: null, loading: false, error: null })
        vi.clearAllMocks()
    })

    it('fetches and stores the proposal when fetching succeeds', async () => {
        // Arrange
        getProposal.mockResolvedValue(PROPOSAL)

        // Act
        await useProposalStore.getState().fetchProposal('brunos')

        // Assert
        const state = useProposalStore.getState()
        expect(state.proposal).toEqual(PROPOSAL)
        expect(state.loading).toBe(false)
        expect(state.error).toBe(null)
        expect(getProposal).toHaveBeenCalledWith('brunos')
    })

    it('forgets the error of an earlier action when a proposal is opened (bug IT2627T06-339)', async () => {
        // Arrange: a rejected approval left its message behind
        useProposalStore.setState({ actionError: 'Het voorstel is afgekeurd door de AI-controle: 4 problemen gevonden.' })
        getProposal.mockResolvedValue(PROPOSAL)

        // Act
        await useProposalStore.getState().fetchProposal('brunos')

        // Assert
        expect(useProposalStore.getState().actionError).toBe(null)
    })

    it('stores the error when fetching fails', async () => {
        // Arrange
        getProposal.mockRejectedValue(new Error('geen mapping gevonden'))

        // Act
        await useProposalStore.getState().fetchProposal('wrong')

        // Assert
        const state = useProposalStore.getState()
        expect(state.proposal).toBeNull()
        expect(state.loading).toBe(false)
        expect(state.error).toBe('geen mapping gevonden')
    })

    it('uses a default message when the error is not an Error', async () => {
        // Arrange
        getProposal.mockRejectedValue('broken')

        // Act
        await useProposalStore.getState().fetchProposal('wrong')

        // Assert
        const state = useProposalStore.getState()
        expect(state.proposal).toBeNull()
        expect(state.loading).toBe(false)
        expect(state.error).toBe("Onbekende fout")
    })

    it('sets loading while fetching', async () => {
        // Arrange
        getProposal.mockResolvedValue(PROPOSAL)

        // Act
        const promise = useProposalStore.getState().fetchProposal('brunos')

        // Assert
        const state = useProposalStore.getState()
        expect(state.loading).toBe(true)

        await promise
    })

    it('clears a previous error when fetching again', async () => {
        // Arrange
        useProposalStore.setState({ error: 'geen mapping gevonden' })
        getProposal.mockResolvedValue(PROPOSAL)
        
        // Act
        await useProposalStore.getState().fetchProposal('brunos')
        
        // Assert
        const state = useProposalStore.getState()
        expect(state.error).toBe(null)
    })

    it('refreshes the proposal without showing the loading state', async () => {
        // Arrange
        useProposalStore.setState({ proposal: { ...PROPOSAL, reviewStatus: 'RUNNING' } })
        getProposal.mockResolvedValue({ ...PROPOSAL, reviewStatus: 'SUCCEEDED' })
        const loadingStates = []
        const unsubscribe = useProposalStore.subscribe((state) => loadingStates.push(state.loading))

        // Act
        await useProposalStore.getState().refreshProposal('brunos')
        unsubscribe()

        // Assert
        expect(useProposalStore.getState().proposal.reviewStatus).toBe('SUCCEEDED')
        expect(loadingStates).not.toContain(true)
    })

    it('shows the error when the proposal is gone during a refresh', async () => {
        // Arrange
        useProposalStore.setState({ proposal: { ...PROPOSAL, conversionStatus: 'RUNNING' } })
        getProposal.mockRejectedValue(new Error('geen mapping gevonden (status 404)'))

        // Act
        await useProposalStore.getState().refreshProposal('brunos')

        // Assert
        const state = useProposalStore.getState()
        expect(state.proposal).toBeNull()
        expect(state.error).toBe('geen mapping gevonden (status 404)')
    })

    it('sets deleteSuccessMessage and clears proposal when deleteProposal succeeds', async () => {
        // Arrange
        useProposalStore.setState({ proposal: PROPOSAL, deleteSuccessMessage: null })
        deleteProposal.mockResolvedValue(true)

        // Act
        const result = await useProposalStore.getState().deleteProposal('brunos', 'v1', 'brunos')

        // Assert
        expect(result).toBe(true)
        const state = useProposalStore.getState()
        expect(state.proposal).toBeNull()
        expect(state.deleteSuccessMessage).toBe('Voorstel voor brunos (v1) is succesvol verwijderd.')
        expect(deleteProposal).toHaveBeenCalledWith('brunos', 'v1', 'inbound', 'brunos')
    })

    it('clears deleteSuccessMessage when clearDeleteSuccessMessage is called', () => {
        // Arrange
        useProposalStore.setState({ deleteSuccessMessage: 'Voorstel voor brunos (v1) is succesvol verwijderd.' })

        // Act
        useProposalStore.getState().clearDeleteSuccessMessage()

        // Assert
        expect(useProposalStore.getState().deleteSuccessMessage).toBeNull()
    })

    it('sets actionError and leaves deleteSuccessMessage unchanged when deleteProposal fails', async () => {
        // Arrange
        useProposalStore.setState({ proposal: PROPOSAL, deleteSuccessMessage: null })
        deleteProposal.mockRejectedValue(new Error('Delete failed'))

        // Act
        const result = await useProposalStore.getState().deleteProposal('brunos', 'v1', 'wrong')

        // Assert
        expect(result).toBe(false)
        const state = useProposalStore.getState()
        expect(state.actionError).toBe('Delete failed')
        expect(state.deleteSuccessMessage).toBeNull()
    })

    it('sets approvalMessage with success and clears proposal when approveProposal succeeds', async () => {
        // Arrange
        useProposalStore.setState({ proposal: PROPOSAL, approvalMessage: null })
        approveProposal.mockResolvedValue(true)

        // Act
        const result = await useProposalStore.getState().approveProposal('brunos', 'v1', 'Valid change')

        // Assert
        expect(result).toBe(true)
        const state = useProposalStore.getState()
        expect(state.proposal).toBeNull()
        expect(state.approvalMessage).toEqual({
            type: 'success',
            title: 'Voorstel goedgekeurd.',
            message: 'Het voorstel is goedgekeurd en geconverteerd naar een Mapping Package.',
        })
        expect(approveProposal).toHaveBeenCalledWith('brunos', 'v1', 'inbound', 'Valid change', false)
    })

    it('sets actionError and approvalMessage error when approveProposal fails', async () => {
        // Arrange
        useProposalStore.setState({ proposal: PROPOSAL, approvalMessage: null })
        approveProposal.mockRejectedValue(new Error('Approve failed'))

        // Act
        const result = await useProposalStore.getState().approveProposal('brunos', 'v1', 'Valid change')

        // Assert
        expect(result).toBe(false)
        const state = useProposalStore.getState()
        expect(state.actionError).toBe('Approve failed')
        expect(state.approvalMessage).toEqual({
            type: 'error',
            title: 'Goedkeuren mislukt.',
            message: 'Approve failed',
        })
    })

    it('IT2627T06-318 passes override true and shows the override message', async () => {
        // Arrange
        useProposalStore.setState({ proposal: PROPOSAL, approvalMessage: null })
        approveProposal.mockResolvedValue(true)

        // Act
        const result = await useProposalStore.getState().approveProposal('brunos', 'v1', 'Bewust afgeweken', true)

        // Assert
        expect(result).toBe(true)
        expect(approveProposal).toHaveBeenCalledWith('brunos', 'v1', 'inbound', 'Bewust afgeweken', true)
        expect(useProposalStore.getState().approvalMessage).toEqual({
            type: 'success',
            title: 'Voorstel goedgekeurd na overschrijving.',
            message: 'De AI-controle is overschreven en het voorstel is geconverteerd naar een Mapping Package.',
        })
    })

    it('IT2627T06-318 shows "Overschrijven mislukt." when the override fails', async () => {
        // Arrange
        useProposalStore.setState({ proposal: PROPOSAL, approvalMessage: null })
        approveProposal.mockRejectedValue(new Error('Omzetting mislukt'))

        // Act
        const result = await useProposalStore.getState().approveProposal('brunos', 'v1', 'Ok', true)

        // Assert
        expect(result).toBe(false)
        expect(useProposalStore.getState().approvalMessage).toEqual({
            type: 'error',
            title: 'Overschrijven mislukt.',
            message: 'Omzetting mislukt',
        })
    })

    it('clears approvalMessage when clearApprovalMessage is called', () => {
        // Arrange
        useProposalStore.setState({
            approvalMessage: { type: 'success', title: 'Ok', message: 'Ready' }
        })

        // Act
        useProposalStore.getState().clearApprovalMessage()

        // Assert
        expect(useProposalStore.getState().approvalMessage).toBeNull()
    })
})