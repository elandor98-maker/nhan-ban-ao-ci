# Nhân Bản Ảo (vn.nhanban.ao)

Ứng dụng ảo hóa Android tiếng Việt: chạy ứng dụng bên trong một môi trường ảo tách biệt ngay trên điện thoại, không cần root, không cần cài thêm bản sao ra hệ thống.

- **Tên ứng dụng:** Nhân Bản Ảo
- **Package:** `vn.nhanban.ao`
- **Giao diện:** tiếng Việt
- **Tính năng chính:** nhân bản/chạy app trong container ảo, nhiều hồ sơ người dùng ảo, đóng băng ứng dụng, giả lập thiết bị, vị trí giả, hỗ trợ cài file `.apks` (split APK), quản lý GMS, thư viện ảnh nội bộ.

## Nguồn gốc & giấy phép

App này được chế lại từ mã nguồn mở, giữ nguyên ruột engine ảo hóa:

- Nền trực tiếp: **Black's BlackBox v4.7.1** của Black00Z — https://github.com/Black00Z/Blacks-BlackBox (bản tại commit `40282a7`)
- Dòng gốc: NewBlackbox (ALEX5402) → BlackBox (FBlackBox / niunaijun) → VirtualApp (asLody) / VirtualAPK (didi)
- Giấy phép: **Apache License 2.0** (xem file `LICENSE` trong repo). Mọi ghi công tác giả gốc được giữ nguyên trong mục Giới thiệu của app.

Thay đổi trong bản này: đổi tên + package (`vn.nhanban.ao`), dịch giao diện chính sang tiếng Việt, icon riêng, khóa ký cố định riêng, build tự động bằng GitHub Actions.

## Build

```bash
./gradlew assembleRelease
```

Cần JDK 21, Android SDK 35, NDK 29.0.13846066. Trên GitHub Actions, workflow `.github/workflows/build.yml` tự build và phát hành APK universal vào mục Releases.

## Lưu ý trung thực

- Engine ảo hóa dạng container **có thể bị một số ứng dụng (như Facebook/Meta) phát hiện** — chỉ nên dùng nick phụ để thử, không dùng cho tài khoản chính quan trọng.
- Một số ứng dụng phụ thuộc mạnh vào Google Play Services / kiểm tra chứng chỉ có thể không chạy được trong môi trường ảo.
