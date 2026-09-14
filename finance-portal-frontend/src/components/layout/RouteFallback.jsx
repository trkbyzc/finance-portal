import { Skeleton } from '../ui/Skeleton';

/**
 * Sayfa kodu inerken gösterilen geçici içerik.
 *
 * <p>Neden dönen bir çember değil: sayfa gövdesinin kabaca şeklini çizmek, boş
 * ekrandan da spinner'dan da daha iyi durur — kullanıcı bir şeyin geldiğini görür
 * ve yerleşim hazır olduğunda zıplama olmaz.
 *
 * <p>Bu bileşen ANA PAKETTE kalmalı (lazy DEĞİL): yükleniyor göstergesinin kendisi
 * yüklenmeyi bekleyemez.
 */
export default function RouteFallback() {
    return (
        <div className="max-w-container mx-auto px-3 sm:px-4 md:px-6 py-8" aria-busy="true">
            <Skeleton className="h-8 w-56 mb-6" />
            <div className="grid grid-cols-1 sm:grid-cols-2 lg:grid-cols-4 gap-4 mb-8">
                {[0, 1, 2, 3].map(i => <Skeleton key={i} className="h-24 rounded-2xl" />)}
            </div>
            <Skeleton className="h-80 rounded-2xl" />
        </div>
    );
}
