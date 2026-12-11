# Phân quyền dữ liệu người dùng

Các router `/api/data` và `/api/bin` bắt buộc đi qua `authenticateToken`.
Middleware hiện đọc cookie `accessToken` và hỗ trợ làm mới bằng cookie
`refreshToken`. Header `Authorization: Bearer ...` chưa được middleware hỗ trợ.

Danh tính thực hiện thao tác chỉ lấy từ `req.user.account` sau khi xác minh JWT.
Không dùng `callerUsername` hoặc `caller` trong request để xác định người gọi.

## Quyền theo thao tác

| Thao tác | Quyền cần có |
| --- | --- |
| Liệt kê/tìm kiếm dữ liệu, upload, tạo/đổi tên/di chuyển/xoá, chuyển đổi, nén/giải nén | Chủ sở hữu |
| Liệt kê/khôi phục/xoá dữ liệu trong thùng rác | Chủ sở hữu |
| Tạo, đổi hoặc thu hồi chia sẻ; xem danh sách người được chia sẻ | Chủ sở hữu |
| Xem danh sách “được chia sẻ cho tôi” | Chính tài khoản trong token |
| Tải file hoặc xem thông tin file | Chủ sở hữu hoặc được chia sẻ `READ`/`WRITE` cho đúng file |
| Ghi nội dung file | Chủ sở hữu hoặc được chia sẻ `WRITE` cho đúng file |
| Tải thư mục dưới dạng ZIP | Chủ sở hữu; không suy rộng quyền chia sẻ file thành quyền đọc cả thư mục |

Các API chỉ dành cho chủ sở hữu có thể bỏ trường `username`/`ownerUsername`
(hoặc `targetUsername` với `share/to-me`). Nếu gửi trường này, giá trị phải khớp
với tài khoản trong token; khác tài khoản hoặc sai kiểu dữ liệu bị trả `403`.
Đường dẫn thư mục riêng luôn được xây dựng từ danh tính trong token, kể cả khi
client gửi tên khác chữ hoa/thường. Client Android hiện có vẫn có thể gửi các
trường tên người dùng như trước.

Riêng upload multipart vẫn cần gửi `username` và `targetPath` **trước** trường
`file`, theo hợp đồng hiện có. Quyền được kiểm tra trước khi tạo thư mục/ghi file.
Trường danh tính bị gửi trùng hoặc thay đổi sau file sẽ bị từ chối và file vừa
upload được dọn dẹp.

Ở API hỗ trợ chia sẻ, `username`/`owner` chỉ chọn chủ file cần truy cập. Server
kiểm tra quyền với tài khoản trong token và đường dẫn tương đối đã chuẩn hoá,
sau đó mở đúng đường dẫn đã kiểm tra. Lỗi truy vấn quyền không cho phép truy cập.
Lỗi nội bộ không trả thông tin SQL hay đường dẫn máy chủ trong nội dung lỗi.
Mỗi lần tải thư mục dùng một thư mục ZIP tạm riêng để tránh lẫn dữ liệu giữa
hai lượt tải đồng thời.

## Kiểm thử

Chạy trong thư mục `BackEnd`:

```powershell
npm run typecheck
npm test
```

Kiểm thử gọi HTTP vào router/controller thật, sử dụng JWT ký thật và filesystem
tạm riêng. Chỉ kết nối SQL Server được thay bằng dữ liệu giả lập; không truy cập
database hay thư mục `data`/`bin` hiện có. Có các ca kiểm tra truy cập chéo tài
khoản, giả danh người gọi, thiếu/sai token, upload, đường dẫn, chia sẻ
`READ`/`WRITE`/thu hồi, thao tác hợp lệ của chủ sở hữu và tải ZIP đồng thời.
Các kiểm thử này không thay thế kiểm thử tích hợp với SQL Server và ứng dụng
Android trên môi trường triển khai.

## Áp dụng cho hệ thống đã có dữ liệu

Khởi động lại backend hoặc triển khai bản build mới để áp dụng bản sửa.
Nếu trước đây API chia sẻ đã được mở cho người dùng, cần đối chiếu các bản ghi
`share_file` hiện có với chủ sở hữu. Bản sửa ngăn tạo/chỉnh sửa quyền trái phép
mới, nhưng không thể phân biệt quyền hợp lệ với quyền đã bị tạo trái phép trước
đó. Không tự động xoá các chia sẻ cũ để tránh làm mất quyền chia sẻ hợp lệ.

Phạm vi bản sửa là phân quyền API dữ liệu/thùng rác; đây không phải chứng nhận
bảo mật cho toàn bộ hệ thống đăng nhập, hạ tầng hay dịch vụ xử lý file.
