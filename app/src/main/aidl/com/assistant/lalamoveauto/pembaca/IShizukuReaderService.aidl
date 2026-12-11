package com.assistant.lalamoveauto.pembaca;

// Kode transaksi ditulis eksplisit agar stabil antar versi.
// destroy() = 16777114 adalah konvensi resmi Shizuku: kode transaksi akhirnya
// FIRST_CALL_TRANSACTION + 16777114 = 16777115 (USER_SERVICE_TRANSACTION_destroy).
interface IShizukuReaderService {
    void destroy() = 16777114;

    // Verifikasi proses shell benar-benar hidup dan merespons.
    boolean ping() = 1;

    String dumpWindowXml() = 2;
    boolean performTap(int x, int y) = 3;
    boolean performSwipe(int startX, int startY, int endX, int endY, int durationMs) = 4;
    int detectPaymentColorHint(int left, int top, int right, int bottom) = 5;

    // UID proses shell: 2000 = shell (ADB / Wireless debugging), 0 = root.
    int serviceUid() = 6;

    // v9: screenshot PNG dari "screencap -p" dikirim lewat pipa (ujung baca), bukan byte[],
    // agar tidak terkena batas sekitar 1 MB per transaksi Binder.
    // Null bila screencap tidak bisa dijalankan di proses UserService.
    ParcelFileDescriptor captureScreenPng() = 7;
}
