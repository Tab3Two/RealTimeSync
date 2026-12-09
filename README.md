# NBK RealTime Sync (Fabric Server-Side Mod)

Mod Fabric thuần phía Server giúp đồng bộ thời gian bầu trời 1:1 theo giờ thực **UTC+7** (`Asia/Ho_Chi_Minh`), tích hợp cơ chế **nằm giường tua mượt 2 chiều (Đêm ↔ Ngày)** mà **Client Vanilla không cần cài mod**, kèm cầu nối Scoreboard `nbk_rt` cho hệ sinh thái Datapack (`NBK_Core` và các dự án sau).

## Tính năng chính
- **Tương thích cao giữa các bản Minecraft 26.x+:** Không dùng Mixin, cấu hình version mở (`minecraft: ">=26.1"`, `fabricloader: ">=0.18.0"`, `fabric-api: "*"`) và có sẵn lớp `VersionCompatBridge` tự thích nghi API đồng hồ (`ServerClockManager` 26.1/26.2 vs 26.3+), quyền lệnh và Actionbar.
- **Tua mượt 2 chiều bằng Giường (không cần lệnh vote):**
  - Cho phép nằm giường cả ban ngày lẫn ban đêm phía Server (Client Vanilla vẫn hiện giao diện nằm giường bình thường).
  - Độ trễ xác nhận **2 giây** để bấm lưu điểm hồi sinh ban ngày không kích hoạt tua nhầm.
  - Ngưỡng **50%** người chơi thật → tua trong **30 giây**, tăng tốc dần đến **5 giây** ở **100%**.
- **Giữ Sáng/Tối 60 phút & Tua mượt 2 phút về giờ thực:** Sau khi tua xong, duy trì trạng thái mới mặc định **60 phút** (`overrideDurationMinutes: 60`), báo trước 1 phút rồi **tua mượt trong 2 phút** (`resyncSmoothSec: 120`) quay về đúng giờ thực `UTC+7` không giật bầu trời.
- **Lọc Bot 24/7 & Spectator:** Tự bỏ qua người ở chế độ Spectator, người mang tag `nbk_time_ignore`, hoặc có tên trong `ignoredPlayers` (mặc định có sẵn `"aterbot"`).
- **Cầu nối Scoreboard (`nbk_rt`):** Tự đẩy `#active=1`, `#epoch`, `#hour`, `#min`, `#sec`, `#day`, `#month`, `#year`, `#override_rem` mỗi giây.

## Cách Build ra file `.jar` bằng GitHub Actions (1–2 phút)
1. Tạo 1 repository mới trên GitHub và đẩy toàn bộ nội dung thư mục này lên nhánh `main`.
2. Mở tab **Actions** → chọn workflow **Build NBK RealTimeSync Mod** vừa tự chạy.
3. Sau khi hoàn tất, kéo xuống mục **Artifacts** và tải `nbk-realtime-sync-jar`, giải nén lấy file `nbk-realtime-sync-1.0.0+26.2.jar` bỏ vào thư mục `mods/` của Server Fabric.
4. *(Tùy chọn khi đổi bản MC mới sau này)*: Vào tab **Actions** → bấm **Run workflow** và nhập thẳng phiên bản `minecraft_version` / `fabric_version` mới mà không cần sửa code.

## Lệnh Admin (`/rt`, yêu cầu OP cấp 2+)
- `/rt status` — Xem giờ thực UTC+7, giờ bầu trời, trạng thái & số người chơi thật.
- `/rt reload` — Nạp lại file `config/nbk_realtime_sync.json`.
- `/rt resync` — Bắt đầu tua mượt (2 phút) về giờ thực ngay (`/rt resync instant` để nhảy tức thì).
- `/rt duration <phút>` — Đổi thời gian giữ Sáng/Tối (mặc định `60`).
- `/rt resync_time <giây>` — Đổi thời gian tua mượt về giờ thực (mặc định `120`).
- `/rt ignore list | add <tên> | remove <tên>` — Quản lý danh sách bot treo máy.
