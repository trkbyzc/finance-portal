import { lazy, Suspense } from 'react';
import { BrowserRouter as Router, Routes, Route } from 'react-router-dom';

import { CurrencyProvider } from './context/CurrencyContext';
import { AuthProvider } from './context/AuthContext';
import { NotificationProvider } from './context/NotificationContext';

import Navbar from './components/layout/Navbar/Navbar.jsx';
import DemoModeBanner from './components/layout/DemoModeBanner.jsx';
import Footer from './components/layout/Footer/Footer.jsx';
import Dashboard from './pages/Dashboard/Dashboard.jsx';

import AuthCallbackPage from "./pages/AuthPage/AuthCallbackPage.jsx";
import CallbackPage from './pages/CallbackPage/CallbackPage';
import ProtectedRoute from './components/ProtectedRoute';
import GlobalTicker from './components/layout/MarketTicker/GlobalTicker';
import ChatWidget from './components/chat/ChatWidget';
import ScrollToTopButton from './components/layout/ScrollToTopButton';
import ScrollToTop from './components/layout/ScrollToTop';
import RouteFallback from './components/layout/RouteFallback.jsx';



/*
 * Sayfalar İSTENDİĞİNDE indirilir.
 *
 * Öncesi: 24 rotanın tamamı tek bir pakette geliyordu. Panoyu açan ziyaretçi
 * admin panelinin, simülasyon modülünün ve grafik kütüphanesinin kodunu da
 * indirmek zorundaydı — hiç girmeyeceği sayfalar için.
 *
 * Dashboard BİLEREK bu listede YOK: en çok açılan sayfa o, ayırmak sadece
 * gereksiz bir bekleme ekler. Auth callback sayfaları da küçük ve giriş
 * akışının ortasında olduğu için statik bırakıldı.
 */
const MarketPage = lazy(() => import('./pages/MarketPage/MarketPage.jsx'));
const NewsPage = lazy(() => import('./pages/NewsPage/NewsPage'));
const NewsDetailPage = lazy(() => import('./pages/NewsDetailPage/NewsDetailPage'));
const LiveMarketPage = lazy(() => import('./pages/LiveMarketPage/LiveMarketPage'));
const InterestPage = lazy(() => import('./pages/InterestPage/InterestPage.jsx'));
const AssetDetailPage = lazy(() => import('./pages/AssetDetailPage/AssetDetailPage'));
const MarketListPage = lazy(() => import('./pages/MarketListPage/MarketListPage.jsx'));
const BankCurrenciesPage = lazy(() => import('./pages/BankCurrenciesPage/BankCurrenciesPage.jsx'));
const TurkishGoldPage = lazy(() => import('./pages/TurkishGoldPage/TurkishGoldPage.jsx'));
const ProfilePage = lazy(() => import('./pages/ProfilePage/ProfilePage'));
const PortfolioPage = lazy(() => import('./pages/PortfolioPage/PortfolioPage'));
const WatchlistPage = lazy(() => import('./pages/WatchlistPage/WatchlistPage'));
const SimulationPage = lazy(() => import('./pages/SimulationPage/SimulationPage'));
const WhatIfPage = lazy(() => import('./pages/WhatIfPage/WhatIfPage'));
const EconomicCalendarPage = lazy(() => import('./pages/EconomicCalendarPage/EconomicCalendarPage'));
const PreferencesPage = lazy(() => import('./pages/PreferencesPage/PreferencesPage'));
const AlarmsPage = lazy(() => import('./pages/AlarmsPage/AlarmsPage'));
const SavedChartsPage = lazy(() => import('./pages/SavedChartsPage/SavedChartsPage'));
const AdminPage = lazy(() => import('./pages/AdminPage/AdminPage.jsx'));

function App() {
    return (
        <AuthProvider>
            <NotificationProvider>
            <CurrencyProvider>
                <Router>
                    <ScrollToTop />
                    <div className="min-h-screen bg-bg text-text font-sans selection:bg-primary selection:text-primary-fg">
                        <DemoModeBanner />
                        <Navbar />
                        <GlobalTicker />
                        <main>
                            <Suspense fallback={<RouteFallback />}>
                            <Routes>
                                <Route path="/" element={<Dashboard />} />
                                <Route path="/markets/:category" element={<MarketPage />} />
                                <Route path="/markets/:category/list" element={<MarketListPage />} />
                                <Route path="/chart/:symbol" element={<AssetDetailPage />} />
                                <Route path="/markets/bank-currencies" element={<BankCurrenciesPage />} />
                                <Route path="/markets/turkish-gold" element={<TurkishGoldPage />} />
                                <Route path="/news" element={<NewsPage />} />
                                <Route path="/news/detail" element={<NewsDetailPage />} />
                                <Route path="/economic-calendar" element={<EconomicCalendarPage />} />
                                <Route path="/markets/live" element={<LiveMarketPage />} />
                                <Route path="/interest" element={<InterestPage />} />

                                {/* Auth Callback (Keycloak'tan dönüş) */}
                                <Route path="/auth/callback" element={<AuthCallbackPage />} />
                                <Route path="/callback" element={<CallbackPage />} />

                                <Route path="/profile" element={<ProtectedRoute><ProfilePage /></ProtectedRoute>} />
                                <Route path="/portfolio" element={<ProtectedRoute><PortfolioPage /></ProtectedRoute>} />
                                <Route path="/watchlist" element={<ProtectedRoute><WatchlistPage /></ProtectedRoute>} />
                                <Route path="/simulation" element={<ProtectedRoute><SimulationPage /></ProtectedRoute>} />
                                <Route path="/what-if" element={<ProtectedRoute><WhatIfPage /></ProtectedRoute>} />
                                <Route path="/admin" element={<ProtectedRoute><AdminPage /></ProtectedRoute>} />
                                <Route path="/preferences" element={<ProtectedRoute><PreferencesPage /></ProtectedRoute>} />
                                <Route path="/alarms" element={<ProtectedRoute><AlarmsPage /></ProtectedRoute>} />
                                <Route path="/saved-charts" element={<ProtectedRoute><SavedChartsPage /></ProtectedRoute>} />
                            </Routes>
                            </Suspense>
                        </main>
                        <Footer />
                        <ChatWidget />
                        <ScrollToTopButton />
                    </div>
                </Router>
            </CurrencyProvider>
            </NotificationProvider>
        </AuthProvider>
    );
}

export default App;
