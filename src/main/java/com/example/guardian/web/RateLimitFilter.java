package com.example.guardian.web;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Üç katmanlı istek koruması. Anahtar artık SUNUCUDA olduğu için (BYOK değil),
 * her istek senin kotandan token harcar — bu yüzden limitler kritik.
 *
 *   1) Dakikalık burst (IP başına)  → spam/DoS'u keser
 *   2) Günlük kota (IP başına)       → tek kullanıcı kotayı sömüremez
 *   3) Global günlük tavan           → "acil fren": biri IP değiştirerek
 *      saldırsa bile toplam harcama sınırlı kalır
 *
 * Not: in-memory ve tek instance içindir (Render free tier). Restart'ta ve
 * her 24 saatlik pencere dolduğunda sayaçlar sıfırlanır. Çok instance'lı
 * üretimde Redis gerekir.
 */
@Component
public class RateLimitFilter extends OncePerRequestFilter {

    // 1) Burst: IP başına dakikada
    private static final int PER_MINUTE = 20;
    private static final long MINUTE_MS = 60_000L;

    // 2) Kota: IP başına günde
    private static final int PER_DAY_PER_IP = 50;
    private static final long DAY_MS = 24 * 60 * 60 * 1000L;

    // 3) Acil fren: tüm kullanıcılar toplam günde
    private static final int GLOBAL_PER_DAY = 2500;

    private final ConcurrentHashMap<String, Window> minuteWindows = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Window> dayWindows = new ConcurrentHashMap<>();
    private Window globalWindow = new Window(System.currentTimeMillis());

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain chain) throws ServletException, IOException {

        if (!request.getRequestURI().startsWith("/api/")) {
            chain.doFilter(request, response);
            return;
        }

        String ip = clientIp(request);
        long now = System.currentTimeMillis();

        // 1) Global günlük tavan (acil fren) — önce bunu kontrol et.
        if (overGlobal(now)) {
            reject(response, "Günlük toplam kota doldu. Lütfen yarın tekrar dene.");
            return;
        }
        // 2) IP başına günlük kota.
        if (overLimit(dayWindows, ip, now, DAY_MS, PER_DAY_PER_IP)) {
            reject(response, "Bugünlük oyun hakkın doldu. Yarın tekrar bekleriz.");
            return;
        }
        // 3) IP başına dakikalık burst.
        if (overLimit(minuteWindows, ip, now, MINUTE_MS, PER_MINUTE)) {
            reject(response, "Çok hızlı gidiyorsun. Birkaç saniye bekleyip tekrar dene.");
            return;
        }

        chain.doFilter(request, response);
    }

    /** Global sayaç tek nesne olduğu için senkronize artırılır. */
    private synchronized boolean overGlobal(long now) {
        if (now - globalWindow.start > DAY_MS) {
            globalWindow = new Window(now);
        } else {
            globalWindow.count++;
        }
        return globalWindow.count > GLOBAL_PER_DAY;
    }

    private boolean overLimit(ConcurrentHashMap<String, Window> windows,
                              String key, long now, long windowMs, int max) {
        Window w = windows.compute(key, (k, existing) -> {
            if (existing == null || now - existing.start > windowMs) {
                return new Window(now);
            }
            existing.count++;
            return existing;
        });
        return w.count > max;
    }

    private void reject(HttpServletResponse response, String message) throws IOException {
        response.setStatus(429); // Too Many Requests
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"error\":\"" + message + "\"}");
    }

    /** Render gibi proxy'ler arkasında gerçek IP, X-Forwarded-For'un ilk değeridir. */
    private String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    private static class Window {
        final long start;
        int count;
        Window(long start) {
            this.start = start;
            this.count = 1;
        }
    }
}