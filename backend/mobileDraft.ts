import { createHash, randomUUID } from 'node:crypto';

type Row = Record<string, any>;
type Tables = Record<string, Row[]>;
type Mutation = { table: string; row: Row; remove?: boolean };

export const operationTable = 'mobile_invoice_draft_operations';

export class MobileContractError extends Error {
  readonly status: number;
  readonly code: string;
  readonly current?: Row;
  constructor(status: number, code: string, message: string, current?: Row) {
    super(message);
    this.status = status;
    this.code = code;
    this.current = current;
  }
}

export function digest(value: unknown): string {
  return createHash('sha256').update(JSON.stringify(value)).digest('hex');
}

export function canonical(value: unknown): unknown {
  if (Array.isArray(value)) return value.map(canonical);
  if (!value || typeof value !== 'object') return value;
  return Object.fromEntries(Object.entries(value).sort(([a], [b]) => a.localeCompare(b))
    .map(([key, val]) => [key, canonical(val)]));
}

export function active(row: Row): boolean {
  return Boolean(row?.id != null && !row.isDeleted && !row.deleted_at && !row.deletedAt &&
    row.isActive !== false && row.status !== 'inactive' && row.status !== 'voided');
}

function invalid(message: string): never {
  throw new MobileContractError(422, 'INVALID_DRAFT', message);
}

function decimal(value: unknown, positive = false): bigint {
  if (typeof value !== 'number' || !Number.isFinite(value)) invalid('عدد نامعتبر است.');
  const raw = value.toString();
  if (!/^\d{1,12}(?:\.\d{1,6})?$/.test(raw)) invalid('تعداد رقم یا اعشار نامعتبر است.');
  const [whole, fraction = ''] = raw.split('.');
  const fixed = BigInt(whole + fraction.padEnd(6, '0'));
  if (positive && fixed === 0n) invalid('تعداد باید مثبت باشد.');
  return fixed;
}

const scale = 1_000_000n;
const percent = 100n * scale;
const totalScale = scale * scale * percent * percent;
const asTotal = (value: bigint) => {
  const rounded = (value * scale + totalScale / 2n) / totalScale;
  if (rounded > BigInt(Number.MAX_SAFE_INTEGER)) invalid('مبلغ فاکتور از محدودهٔ مجاز بیشتر است.');
  return Number(rounded) / Number(scale);
};

function identifier(value: unknown): string {
  if (typeof value !== 'string' || value.length > 128 || !value.trim() || /[\u0000-\u001f]/.test(value)) invalid('شناسهٔ مرجع نامعتبر است.');
  return value;
}

function day(value: unknown): string {
  if (typeof value !== 'string' || !/^\d{4}-\d{2}-\d{2}$/.test(value) ||
      !Number.isFinite(Date.parse(value)) || new Date(value).toISOString().slice(0, 10) !== value) {
    invalid('تاریخ میلادی معتبر نیست.');
  }
  return value;
}

function fields(row: Row, keys: string[]) {
  const numeric = new Set(['version', 'updatedAt', 'totalAmount', 'overallDiscountPercent', 'paidAmount',
    'quantity', 'unitPrice', 'discountPercent', 'taxPercent', 'totalPrice']);
  return keys.map(key => {
    const value = row[key];
    if (value == null) return '';
    if (key === 'date' || key === 'dueDate') return value instanceof Date ? value.toISOString().slice(0, 10) : String(value).slice(0, 10);
    if (numeric.has(key)) return String(Number(value));
    return String(value);
  });
}

const headerFields = ['id', 'type', 'version', 'invoiceNumber', 'status', 'isDraft', 'updatedAt', 'date',
  'personId', 'customerId', 'supplierId', 'warehouseId', 'currency', 'title', 'note', 'description',
  'totalAmount', 'overallDiscountPercent', 'paidAmount', 'paymentStatus', 'dueDate', 'sellerInvoiceNumber'];
const itemFields = ['id', 'productId', 'productName', 'quantity', 'selectedUnit', 'unitPrice', 'discountPercent',
  'taxPercent', 'warehouseId', 'totalPrice', 'description'];

function fingerprint(header: Row, children: Row[]) {
  return digest([fields(header, headerFields),
    children.map(item => fields(item, itemFields)).sort((a, b) => a[0].localeCompare(b[0]))]);
}

function lines(data: Tables, table: string, id: string) {
  return (data[table] || []).filter(row => String(row.invoiceId ?? row.invoice_id) === id);
}

function view(header: Row, items: Row[] = []) {
  return {
    id: String(header.id), type: header.type, invoiceNumber: header.invoiceNumber, version: Number(header.version || 1),
    status: header.status || (header.isDraft ? 'draft' : 'final'), currency: header.currency,
    totalAmount: Number(header.totalAmount || 0), items: items.map(item => ({
      productId: String(item.productId ?? item.product_id), productName: item.productName, quantity: Number(item.quantity),
      selectedUnit: item.selectedUnit, unitPrice: Number(item.unitPrice), discountPercent: Number(item.discountPercent),
      taxPercent: Number(item.taxPercent || 0),
    })),
    personId: header.personId ?? header.customerId ?? header.supplierId,
    warehouseId: header.warehouseId, date: String(header.date ?? '').slice(0, 10),
  };
}

export function draftTables(type: 'sale' | 'purchase') {
  const prefix = type === 'sale' ? 'sales' : 'purchase';
  return { headers: prefix + '_invoices', items: prefix + '_invoice_items' };
}

export function readDraft(data: Tables, type: 'sale' | 'purchase', id: string) {
  const tables = draftTables(type);
  const header = (data[tables.headers] || []).find(row => String(row.id) === id);
  return header && view(header, lines(data, tables.items, id));
}

export function planDraft(data: Tables, body: Row, owner: string, targetId: string | null, store: string,
  ratioDirection: (product: Row) => string) {
  const { type, operationId } = body;
  if (type !== 'sale' && type !== 'purchase') invalid('نوع پیش‌نویس معتبر نیست.');
  if (typeof operationId !== 'string' || !/^[0-9a-f]{32}$/.test(operationId)) invalid('شناسهٔ عملیات معتبر نیست.');
  const operationKey = digest([store, owner, operationId]);
  const signature = digest([targetId, canonical(body)]);
  const operations = data[operationTable] || [];
  const previous = operations.find(row => row.id === operationKey);
  if (previous) {
    if (previous.signature !== signature) {
      throw new MobileContractError(409, 'OPERATION_MISMATCH', 'شناسهٔ عملیات به درخواست دیگری تعلق دارد.');
    }
    return { changes: [], result: { status: 200, data: JSON.parse(previous.result_json) } };
  }
  if (targetId == null && body.version != null) invalid('نسخه تنها برای ویرایش پذیرفته می‌شود.');
  if (targetId != null && (!Number.isSafeInteger(body.version) || body.version < 1)) invalid('نسخهٔ پیش‌نویس معتبر نیست.');
  const tables = draftTables(type);
  const id = targetId ?? randomUUID();
  const old = (data[tables.headers] || []).find(row => String(row.id) === id);
  const master = (data.invoices || []).find(row => String(row.id) === id);
  const oldItems = lines(data, tables.items, id);
  if (targetId) {
    if (!old || !master || old.isDeleted || master.isDeleted) {
      throw new MobileContractError(409, 'DRAFT_MISSING', 'پیش‌نویس در سامانه حذف شده است.');
    }
    const last = operations.find(row => row.draft_id === id && Number(row.draft_version) === body.version && row.store_id === store);
    if (!last || !old.isDraft || old.status !== 'draft' || !master.isDraft || master.status !== 'draft' ||
        Number(old.version) !== body.version || Number(master.version) !== body.version ||
        fingerprint(old, oldItems) !== last.draft_fingerprint ||
        fingerprint(master, lines(data, 'invoice_items', id)) !== last.draft_fingerprint) {
      const current = [master, old].find(row => !row.isDraft || row.status !== 'draft')
        ?? (last && fingerprint(old, oldItems) === last.draft_fingerprint ? master : old);
      throw new MobileContractError(409, 'DRAFT_CONFLICT', 'نسخهٔ پیش‌نویس در سامانه تغییر کرده است.',
        view(current, current === master ? lines(data, 'invoice_items', id) : oldItems));
    }
  }

  const personId = identifier(body.personId);
  const warehouseId = identifier(body.warehouseId);
  const date = day(body.date);
  const person = (data.persons || []).find(row => String(row.id) === personId && active(row));
  const warehouse = (data.warehouses || []).find(row => String(row.id) === warehouseId && active(row));
  const year = (data.financial_years || []).find(row => row.status === 'open' && !row.isClosed &&
    String(row.startDate).slice(0, 10) <= date && date <= String(row.endDate).slice(0, 10));
  if (!person || !warehouse || !year) invalid('طرف‌حساب، انبار یا دورهٔ مالی فعال نیست.');
  const profile = data.company_profile?.[0];
  const currency = profile?.currency;
  if (typeof currency !== 'string' || !currency.trim()) invalid('ارز پایه در تنظیمات کسب‌وکار تعیین نشده است.');
  if (!Array.isArray(body.items) || body.items.length < 1 || body.items.length > 200) invalid('تعداد اقلام باید بین ۱ تا ۲۰۰ باشد.');
  const products = new Map((data.products || []).filter(active).map(row => [String(row.id), row]));
  let total = 0n;
  let subtotal = 0n;
  let totalTax = 0n;
  let totalDiscount = 0n;
  const items = body.items.map((line: Row, position: number) => {
    if (!line || typeof line !== 'object') invalid('قلم فاکتور نامعتبر است.');
    const productId = identifier(line.productId);
    const product = products.get(productId);
    if (!product) invalid('کالای انتخاب‌شده فعال نیست.');
    const selectedUnit = identifier(line.selectedUnit);
    const secondary = Boolean(product.secondaryUnit && product.secondaryUnit === selectedUnit && product.unit !== selectedUnit);
    const ratio = Number(product.unitRatio || 0);
    if (selectedUnit !== product.unit && (!secondary || !Number.isFinite(ratio) || ratio <= 0)) {
      invalid('واحد انتخاب‌شده معتبر نیست.');
    }
    const direction = ratioDirection(product);
    const factor = !secondary ? 1 : direction === 'main_to_secondary' ? 1 / ratio : ratio;
    const quantity = decimal(line.quantity, true);
    const price = decimal(line.unitPrice);
    const discountPercent = decimal(line.discountPercent ?? 0);
    const taxPercent = decimal(line.taxPercent ?? 0);
    if (discountPercent > percent || taxPercent > percent) invalid('تخفیف و مالیات باید بین صفر و صد باشند.');
    const raw = quantity * price * percent * percent;
    const discount = quantity * price * discountPercent * percent;
    const tax = quantity * price * (percent - discountPercent) * taxPercent;
    subtotal += raw;
    totalDiscount += discount;
    totalTax += tax;
    total += raw - discount + tax;
    return {
      id: randomUUID(), position, invoiceId: id, invoice_id: id, warehouseId, productId, product_id: productId,
      productName: product.name, quantity: line.quantity, unitPrice: line.unitPrice, selectedUnit,
      discountPercent: Number(discountPercent) / Number(scale), taxPercent: Number(taxPercent) / Number(scale),
      unitRatio: secondary ? ratio : 1, unitRatioDirection: direction, isSecondaryUnit: secondary,
      baseQuantity: line.quantity * factor, baseUnitPrice: line.unitPrice / factor,
      discount: asTotal(discount), tax: asTotal(tax), totalPrice: asTotal(raw - discount + tax),
    };
  });

  // Draft numbers have their own prefix and do not consume the posting counter.
  const isoTime = Math.max(Date.now(), Number(old?.updatedAt || 0) + 1);
  const header = {
    id, invoiceNumber: old?.invoiceNumber || 'D-' + id, type, status: 'draft', isDraft: true,
    version: Number(old?.version || 0) + 1, date, currency, warehouseId, personId,
    customerId: personId, supplierId: type === 'purchase' ? personId : null,
    customerName: person.name, fiscalYearId: String(year.id), totalAmount: asTotal(total),
    subtotal: asTotal(subtotal), totalDiscount: asTotal(totalDiscount), totalTax: asTotal(totalTax),
    grandTotal: asTotal(total), overallDiscountPercent: 0, paymentStatus: 'unpaid',
    paidAmount: 0, createdAt: old?.createdAt || isoTime, updatedAt: isoTime,
  };
  const confirmation = view(header, items);
  const changes: Mutation[] = [];
  for (const [headerTable, itemTable] of [[tables.headers, tables.items], ['invoices', 'invoice_items']]) {
    changes.push({ table: headerTable, row: header });
    changes.push(...lines(data, itemTable, id).map(row => ({ table: itemTable, row, remove: true })));
    changes.push(...items.map(row => ({ table: itemTable, row })));
  }
  changes.push({ table: operationTable, row: {
    id: operationKey, store_id: store, owner_id: owner, operation_id: operationId, draft_id: id,
    draft_version: header.version, draft_fingerprint: fingerprint(header, items), signature, result_json: JSON.stringify(confirmation),
  } });
  return { changes, result: { status: targetId ? 200 : 201, data: confirmation } };
}

