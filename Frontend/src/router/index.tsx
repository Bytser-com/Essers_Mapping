import { createBrowserRouter } from 'react-router-dom'
import App from '../App'
import ProtectedRoute from '../components/ProtectedRoute'
import AuthCallbackPage from '../pages/AuthCallbackPage'
import Home from '../pages/Home'
import VersionControl from '../pages/VersionControl'
import ProposalPage from '../pages/ProposalPage'
import ProposalResetPage from '../pages/ProposalResetPage'
import PackageVersions from '../pages/PackageVersions'
import PackageVersionDetail from '../pages/PackageVersionDetail'

const protectedApp = (
  <ProtectedRoute>
    <App />
  </ProtectedRoute>
)

const router = createBrowserRouter([
  {
    path: '/',
    element: protectedApp,
    children: [
      {
        index: true,
        element: <Home />,
      },
      {
        path: 'version-control',
        element: <VersionControl />,
      },
      {
        path: 'package-versions/:company/:packageType',
        element: <PackageVersions />,
      },
      {
        path: 'proposals/reset',
        element: <ProposalResetPage />,
      },
      {
        path: 'package-versions/:company/:packageType/:version',
        element: <PackageVersionDetail />
      },
    ],
  },
  {
    path: '/proposals/reset',
    element: protectedApp,
    children: [
      {
        index: true,
        element: <ProposalResetPage />,
      },
    ],
  },
  {
    path: '/proposals/:company',
    element: protectedApp,
    children: [
      {
        index: true,
        element: <ProposalPage />,
      },
    ],
  },
  {
    path: '/auth/callback',
    element: <AuthCallbackPage />,
  },
])

export default router