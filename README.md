# Solitaire Bot (Android)

Bot tự động chơi game **Klondike Solitaire** trên Android (không cần root), sử dụng:
- **MediaProjection API** để chụp màn hình game theo thời gian thực
- **AccessibilityService** để thực hiện thao tác chạm / kéo lá bài
- **Floating Overlay** để điều khiển nhanh ngay trên màn hình game
- **Auto-Update** tự động kiểm tra và tải bản APK mới nhất từ GitHub Releases

## Cài đặt & Sử dụng
1. Tải file `.apk` mới nhất trong mục **Releases** của repo này và cài đặt.
2. Mở **Solitaire Bot** và cấp 2 quyền:
   - **Hiển thị trên ứng dụng khác** (Overlay)
   - **Trợ năng (Solitaire Bot Auto-Touch)**
3. Bấm **🚀 Bật Bot (Hiện nút nổi)** và cho phép chụp màn hình.
4. Chuyển sang game Solitaire và bấm **▶ Chạy**.

## Các nút trên bảng điều khiển nổi
- **▶ Chạy / ⏸ Dừng**: Bật hoặc tạm dừng bot.
- **⏭ 1**: Chạy thử đúng 1 nước đi.
- **👁**: Quét màn hình và hiển thị các lá bài bot đang nhận diện được.
- **0.5x / 1x / 2x**: Đổi tốc độ thao tác.
- **✕**: Đóng bảng nổi.

## Cách bot chơi
- Bot **chạm** vào lá bài để game tự đưa tới chỗ hợp lệ, chỉ kéo khi có nhiều chỗ để chọn hoặc khi chạm không ăn.
- Bot nhớ thứ tự chồng bài rút (rút 1 hoặc 3 lá) và chơi thử hàng trăm ván giả lập trước mỗi nước để chọn nước tốt nhất. Vì vậy đôi khi nó rút xem hết bài trước rồi mới đi.
- **Nhớ bài từng màn**: game chia mỗi màn y như nhau, nên bot ghi lại các lá đã lật và thứ tự chồng rút. Thua thì bot tự bấm chơi lại và đi đường khác; khi đã biết đủ bài, nó dò ra đường thắng (hiện 🎯) rồi đi theo.
- Bot dùng nút ↩ (lùi 1 nước) để lật thử một lá úp rồi chọn nước tốt hơn. Nút không ăn thì bot tự bỏ qua.
- Có những màn không thể thắng. Khi chơi lại mà không lật thêm được lá nào mới, bot sẽ dừng và báo để bạn đổi màn.

## Khi đang quay màn hình
Android chỉ cho một ứng dụng chụp màn hình tại một thời điểm, nên trình quay màn hình sẽ ngắt quyền chụp của bot. Từ v1.4.0 (Android 11 trở lên) bot tự chuyển sang chụp qua **Trợ năng** và chơi tiếp. Nếu bot báo *Mất quyền chụp màn hình*, hãy tắt rồi bật lại Trợ năng cho Solitaire Bot.

## Tự động cập nhật
Ứng dụng tự kiểm tra bản phát hành mới trên `https://github.com/Yuhnusfuii/solitairebot/releases/latest` mỗi khi mở app (hoặc khi bấm **🔄 Kiểm tra cập nhật**).
