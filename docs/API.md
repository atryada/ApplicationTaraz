# قرارداد ارتباط تراز همراه

این تطبیق از سند طراحی و بررسی سورس محلی `Store-accounting-system-51` تهیه شده است. «موجود و پایدار» یعنی مسیر اصلی در کد موجود است و پاسخ تولیدی دارد. وضعیت استقرار هر سرور در آزمون اتصال بررسی می‌شود.

| قابلیت | مسیر | وضعیت | آزمون |
| --- | --- | --- | --- |
| کشف LAN | UDP 43851 با `TARAZ/1 <32 hex>` | موجود و پایدار | ارسال nonce و مقایسهٔ فیلد query |
| فرایند سرور و مخزن داده | `GET /api/health` و `GET /api/v1/mobile/status` | موجود و پایدار | بررسی جداگانه با قطع اتصال دیتابیس |
| نشست و کد دومرحله‌ای | `POST /api/auth/login`، `/verify-otp` و `/refresh` زیر همان پیشوند | موجود و پایدار | ورود، کد معتبر و منقضی، تمدید و تغییر حساب |
| انتخاب کسب‌وکار و مجوز | `GET /api/databases` و `GET /api/v1/mobile/auth/my-permissions` | موجود و پایدار | کاربر فروش، حسابدار و کاربر بدون مجوز |
| مراجع رسید | `GET /api/v1/mobile/receipts/bootstrap` | موجود و پایدار | تطبیق userId و storeId و کنترل حساب، صندوق، ارز و دورهٔ باز |
| دریافت و پرداخت | `POST /api/receipts` | موجود و پایدار | قطع پاسخ پس از ثبت و شمارش عملیات با همان operationId |
| تعریف شخص | `POST /api/persons/record` | موجود و پایدار | ایجاد، بررسی 409 تشابه و کنترل هر دو انتخاب |
| ماندهٔ حساب اشخاص | `GET /api/reports/balances` | موجود و پایدار در تراز | مقایسهٔ مانده قبل و بعد از ثبت رسید با گزارش تراز |
| جستجوی مشخصات اشخاص | `GET /api/data/persons?search=…&searchField=all&page=1&pageSize=100` | موجود در تراز | تطبیق همراه، تلفن ثابت و ایمیل |
| گزارش معین شخص | `GET /api/persons/:id/workspace` | موجود در تراز | تطبیق جمع و ردیف‌های سند با ثبت رسید |
| فهرست چک دریافتنی و پرداختنی | `GET /api/v2/mobile/checks/received` و `GET /api/v2/mobile/checks/issued` | در تغییرات بک‌اند همراه | آزمون جهت چک، مجوز فهرست و حذف برگهٔ خام و رکورد حذف‌شده |
| ثبت گردش پروندهٔ چک | `POST /api/checks/:kind/:id/status` | موجود در تراز | ثبت گردش، کنترل نسخهٔ قدیمی و بازخوانی فهرست |
| ثبت کالای فروش همراه | `POST /api/v2/mobile/products` | در تغییرات بک‌اند همراه | ایجاد با موجودی صفر، تکرار ایمن با شناسهٔ یکسان و انتخاب در پیش‌نویس |
| مراجع تکمیلی | `GET /api/v2/mobile/reference-data` | نیازمند توسعه در نصب فعلی. سورس تغییرات تحویل شده است. | صفحه‌بندی، تغییر snapshot و مجوز هر نوع مرجع |
| ایجاد، خواندن و ویرایش پیش‌نویس | `POST /api/v2/mobile/invoice-drafts` و `GET/PATCH /api/v2/mobile/invoice-drafts/:id` | نیازمند توسعه در نصب فعلی. سورس تغییرات تحویل شده است. | تکرار، تغییر هم‌زمان در وب، قطعی‌شدن و مقایسهٔ آثار جانبی |
| بازیابی نتیجهٔ پیش‌نویس | `GET /api/v2/mobile/operations/:id` | نیازمند توسعه در نصب فعلی. سورس تغییرات تحویل شده است. | نتیجه با همان شناسه فقط برای مالک و کسب‌وکار |
| مسیرهای نمونه | `/api/v1/mobile/receipts/receive`، `invoices/sale`، `products/search` و `sync/batch` | نمونه | بازبینی کد. اپ آن‌ها را فراخوانی نمی‌کند. |

در سرور فاقد مراجع v2، فروش سریع از `GET /api/data/products` و `GET /api/data/warehouses` و مراجع مورد نیاز کسب‌وکار استفاده می‌کند. ثبت اولیه از `POST /api/data/products/append` و `POST /api/data/sales_invoices/append` انجام می‌شود. در هر دو مسیر، عملیات با شناسهٔ ثابت و سرآیند تأیید آفلاین تطبیق داده می‌شود. پیش‌نویس با `status=draft` و `isDraft=true` ذخیره می‌شود. ویرایش پیش‌نویسِ ارسال‌شده همچنان به v2 نیاز دارد.

## نشست و وضعیت

- `GET /api/health` باید 200 و `{"status":"ok"}` برگرداند. پاسخ کشف UDP شامل `query`، `name`، `port`، `scheme` و در صورت تنظیم `origin` است. origin معتبر HTTPS مقدم است.
- `POST /api/auth/login` با `username,password` می‌تواند `requireOTP:true,tempToken` برگرداند. `POST /api/auth/verify-otp` با `tempToken,otp` پاسخ نهایی دارای `user.id` و `accessToken` می‌دهد. سرور کوکی `refreshToken` را تنظیم می‌کند. `POST /api/auth/refresh` با کوکی و `{"userId":"…"}` برای همان کاربر توکن تازه می‌دهد.
- درخواست کاری `Authorization: Bearer …`، `x-store-id` و `x-taraz-client: android` می‌فرستد. پاسخ `GET /api/databases` دارای `databases[{id,name}]` است. شناسهٔ دسترسی از عضویت و مجوز سمت سرور تعیین می‌شود.
- وضعیت داده با `database:"available"`، `database:"unavailable"` یا 503 با `code:"POSTGRES_UNAVAILABLE"` تشخیص داده می‌شود. 401 یا 403 وضعیت پایگاه داده را مشخص نمی‌کند.

## رسید و شخص

- رسید `operationId,type,personId,paymentChannel,resourceId,amount,currency,date` و در صورت ورود `time,trackingNumber,description` می‌فرستد. `type` یکی از `receive,pay` و روش یکی از `cashbox,transfer,card,pos` است. تاریخ `YYYY-MM-DD` میلادی است. مبلغ عددی در ارز پایه است. سرور برای ثبت جدید 201 و برای تکرار سازگار 200 با `data.id,data.receiptNumber` برمی‌گرداند.
- شخص `id,personMutationId,personType,name,role,roles`، نام و نام خانوادگی برای `real` یا نام شرکت برای `legal` می‌فرستد. `groupId,mobile,phone,email,address,nationalId` اختیاری‌اند. پاسخ 200 شیء شخص است و `id,personCode` از آن خوانده می‌شود. تشابه با `409 PERSON_DUPLICATES_REQUIRE_CONFIRMATION` و `review:{token,matches:[{person,reasons:[{field,title}]}]}` گزارش می‌شود. پس از رد قطعی، تأیید آگاهانه `duplicateConfirmation` را همراه همان شناسهٔ شخص و یک شناسهٔ جدید برای پیام صف می‌فرستد.
- پیام صف در هر دو مسیر `x-offline-user` و `x-offline-operation` دارد. شناسهٔ عملیات دقیقاً ۳۲ رقم هگز کوچک است. پاسخ موفق باید `X-Offline-Ack` منطبق و شناسه و شماره یا کد سند داشته باشد. در صورت گم شدن پاسخ، همان بدنه و شناسه فرستاده می‌شود.

## مراجع تکمیلی

پاسخ فهرست چک شامل `userId,storeId,direction,rows` است. ردیف‌ها شناسه، شمارهٔ چک، شناسهٔ صیاد، مبلغ، ارز، سررسید، وضعیت، نام طرف‌حساب و بانک دارند. این مسیر برای خواندن فهرست است و مجوز `received_checks_page` یا `issued_checks_page` را برای زبانهٔ متناظر بررسی می‌کند.

وقتی مسیر همراه با ۴۰۴ یا صفحهٔ HTML پاسخ دهد، برنامه هویت و مجوز صفحه را از `GET /api/auth/me` بررسی می‌کند و فهرست صفحه‌بندی‌شدهٔ `GET /api/data/received_checks` یا `GET /api/data/issued_checks` را از کسب‌وکار فعال می‌خواند. خطای مجوز مسیر همراه به کاربر گزارش می‌شود.

تغییر وضعیت `status,version,date,description` و در صورت نیاز `bankAccountId`، `assignedToId` یا `settlementReceiptNumber` را به مسیر اصلی پروندهٔ چک می‌فرستد. تاریخ گردش میلادی است و پیش از ارسال از تاریخ شمسی تبدیل می‌شود. در صورت نرسیدن پاسخ، برنامه فهرست را بازخوانی می‌کند تا شناسه، وضعیت و نسخهٔ جدید را تأیید کند. نسخهٔ قدیمی با ۴۰۹ رد می‌شود.

فهرست اشخاص مانده را از گزارش موجود تراز با مجوز `debts_credits` دریافت می‌کند. پاسخ باید شناسهٔ کسب‌وکار فعال را در `x-store-id` و گزارش کامل را در `data` داشته باشد. گوشی فقط شناسهٔ شخص، مانده و زمان دریافت را برای همان فضای کار ذخیره می‌کند. ماندهٔ مثبت بدهکار، منفی بستانکار و صفر تسویه است. ماندهٔ آفلاین مقدار آخرین دریافت موفق است و عملیات محلیِ در صف در آن محاسبه نمی‌شوند.

`GET /api/v2/mobile/reference-data?kind=products&limit=200&cursor=…`

`kind` یکی از `profile,persons,products,warehouses,person_roles,person_groups` است. حد صفحه ۱ تا ۲۰۰ است. بدنهٔ پاسخ `{userId,storeId,snapshotVersion,items,nextCursor}` است. همهٔ صفحات تصویر یک بارگیری باید نسخه و مالک یکسان داشته باشند. `nextCursor:null` یعنی پایان. تغییر تصویر 409 با `SNAPSHOT_CHANGED` است. پس از تکمیل، کل تصویر محلی در یک تراکنش جایگزین می‌شود. مراجع غیرفعال یا حذف‌شده در تصویر فعال جایی ندارند.

هر مرجع `id,name` دارد. `profile` علاوه‌بر آن `currency,financialYears[{startDate,endDate}]` دارد. `products` دارای `code,barcode,units[{name,factor}],salePrice,purchasePrice,taxPercent` است. قیمت برحسب مجوز نوع فاکتور برگردانده می‌شود. factor تعداد واحد پایه به ازای یک واحد انتخابی است. `persons`، `person_roles` و `person_groups` می‌توانند `code` داشته باشند.

## پیش‌نویس فاکتور

```json
{
  "operationId": "11223344556677889900aabbccddeeff",
  "type": "sale",
  "personId": "p12",
  "warehouseId": "w1",
  "date": "2026-12-06",
  "items": [
    {"productId": "k1", "quantity": 2, "unitPrice": 100000, "selectedUnit": "عدد", "discountPercent": 10, "taxPercent": 0}
  ]
}
```

- نوع `sale` یا `purchase` است. مسیر ایجاد 201 و مسیر ویرایش 200 برمی‌گرداند. ویرایش `version` قبلی را هم در بدنه دارد. پاسخ `{data:{id,invoiceNumber,version,status,type,currency,totalAmount,personId,warehouseId,date,items}}` و سرآیند `X-Offline-Ack` منطبق دارد. وضعیت تأیید باید `draft` باشد. بازیابی سند با پارامتر `?type=sale|purchase` انجام می‌شود.
- مجوز ایجاد فروش یا خرید و عضویت در کسب‌وکار لازم است. شخص و انبار فعال، تاریخ در دورهٔ باز، ۱ تا ۲۰۰ ردیف، مقدار مثبت، قیمت نامنفی و درصدهای صفر تا صد پذیرفته می‌شوند. واحد از مرجع جاری اعتبارسنجی می‌شود. قیمت واحد انتخابی همراه نام و ضریب واحد در قلم ثبت می‌شود. مالیات روی مبلغ پس از تخفیف محاسبه و نتیجه در شش رقم اعشار گرد می‌شود. تطبیق با داده‌ها و تنظیمات نصب مشتری بخشی از آزمون استقرار است.
- ایجاد فقط سربرگ، اقلام و نتیجهٔ عملیات را در یک تراکنش ذخیره می‌کند. تکرار همان درخواست همان تأیید را با 200 برمی‌گرداند. بدنهٔ متفاوت برای همان operationId خطای 409 با `OPERATION_MISMATCH` می‌دهد. نسخهٔ عوض‌شده، قطعی‌شده یا حذف‌شده 409 می‌دهد. پاسخ تعارض نسخهٔ فعلی را در `current` نشان می‌دهد.
- 401 ورود مجدد همان کاربر را لازم می‌کند. 403 در صف برای بازبینی مجوز می‌ماند. 400 و 422 رد اعتبارسنجی‌اند. قطع پاسخ، 408، 425، 429 و 5xx با فاصلهٔ افزایشی تکرار می‌شوند. 409 با نوع و جزئیات برای بررسی نگهداری می‌شود.

