import { Router, type Request, type Response, type NextFunction } from 'express';
import { getActivePgPool, storeContext } from '../db/connection';
import { getDbData } from '../db/kv-store';
import { commitRows } from '../db/commit-rows';
import { isDeletedPerson, isInactivePerson } from '../db/person-integrity';
import { workspaceUser } from '../middleware/personOperations';
import { hasPagePermission } from '../utils/permissionUtils';
import { getUnitRatioDirection } from '../utils/unitConversion';
import { getCheckTransitions, isDigitalCheck } from '../utils/checkLifecycle';
import { active, canonical, digest, draftTables, MobileContractError, operationTable, planDraft, readDraft } from './mobileDraft';

export const mobileV2Router = Router();
type Row = Record<string, any>;

const sensitiveV1Paths = new Set(['/api/v1/mobile/status', '/api/v1/mobile/auth/my-permissions',
  '/api/v1/mobile/receipts/bootstrap', '/api/receipts', '/api/persons/record', '/api/reports/balances', '/api/data/persons']);
const legacyCheckPages: Record<string, string> = {
  '/api/data/received_checks': 'received_checks_page',
  '/api/data/issued_checks': 'issued_checks_page',
  '/api/data/checkbooks': 'issued_checks_page',
};

let membershipSource = '';
let membership = new Map<string, Set<string>>();
function members() {
  const source = process.env.TARAZ_MOBILE_STORE_MEMBERS ?? '{}';
  if (source !== membershipSource) {
    const parsed: unknown = JSON.parse(source);
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('Membership configuration must be an object.');
    const next = new Map<string, Set<string>>();
    for (const [user, stores] of Object.entries(parsed)) {
      if (!Array.isArray(stores) || !stores.every(store => typeof store === 'string' && /^[A-Za-z0-9_-]{1,128}$/.test(store))) {
        throw new Error('Membership configuration contains an invalid store ID.');
      }
      next.set(user, new Set(stores));
    }
    membership = next;
    membershipSource = source;
  }
  return membership;
}

/** Mount after authMiddleware and before storeContextMiddleware. */
export async function guardMobileStore(req: Request, res: Response, next: NextFunction) {
  const pathname = req.path.toLowerCase().replace(/\/+$/, '');
  const isMobileV2 = pathname.startsWith('/api/v2/mobile/');
  const isPersonWorkspace = /^\/api\/persons\/[^/]+\/workspace$/.test(pathname);
  const isCheckMovement = req.method === 'POST' && /^\/api\/checks\/(issued|received)\/[^/]+\/status$/.test(pathname);
  const checkPage = req.method === 'GET' ? legacyCheckPages[pathname] : undefined;
  const isNativeV1 = req.get('x-taraz-client') === 'android' &&
    (sensitiveV1Paths.has(pathname) || isPersonWorkspace || isCheckMovement || Boolean(checkPage));
  if (!isMobileV2 && !isNativeV1) return next();
  try {
    const user = await workspaceUser(req);
    if (!user) return res.status(401).json({ error: 'برای ادامه وارد سامانه شوید.' });
    let configured: Map<string, Set<string>>;
    try { configured = members(); }
    catch {
      return res.status(503).json({ code: 'MEMBERSHIP_UNAVAILABLE', error: 'پیکربندی دسترسی کسب‌وکار در دسترس نیست.' });
    }
    const store = req.get('x-store-id');
    if (!store || !configured.get(String(user.id))?.has(store)) {
      return res.status(403).json({ code: 'STORE_FORBIDDEN', error: 'دسترسی همراه برای این کسب‌وکار فعال نشده است.' });
    }
    if (isNativeV1 && pathname === '/api/data/persons' &&
        !hasPagePermission(user, 'persons') && !hasPagePermission(user, 'person_profile')) {
      return res.status(403).json({ error: 'مجوز جستجوی مشخصات اشخاص را ندارید.' });
    }
    if (isNativeV1 && checkPage && !hasPagePermission(user, checkPage)) {
      return res.status(403).json({ error: 'مجوز مشاهدهٔ این فهرست چک را ندارید.' });
    }
    return next();
  } catch (error) { next(error); }
}

const selected = (row: Row) => ({ id: String(row.id), name: String(row.name || row.title || row.id) });
const permitted = (user: any, type: string) => hasPagePermission(user, type === 'sale' ? 'create_sale' : 'create_purchase');
const stale = () => new MobileContractError(409, 'SNAPSHOT_CHANGED', 'مراجع تغییر کرده‌اند. بارگیری را از ابتدا انجام دهید.');
const forEachKind: Record<string, (user: any) => boolean> = {
  profile: user => permitted(user, 'sale') || permitted(user, 'purchase') || hasPagePermission(user, 'persons'),
  persons: user => permitted(user, 'sale') || permitted(user, 'purchase') || hasPagePermission(user, 'persons'),
  products: user => permitted(user, 'sale') || permitted(user, 'purchase'),
  warehouses: user => permitted(user, 'sale') || permitted(user, 'purchase'),
  person_roles: user => hasPagePermission(user, 'persons'),
  person_groups: user => hasPagePermission(user, 'persons'),
};
const sorted = (rows: Row[]) => rows.sort((a, b) => String(a.id).localeCompare(String(b.id), 'en'));

async function referenceSnapshot(user: any) {
  const allowed = Object.keys(forEachKind).filter(kind => forEachKind[kind](user));
  return Object.fromEntries(await Promise.all(allowed.map(async kind => {
    if (kind === 'profile') {
      const [profile, years] = await Promise.all([getDbData('company_profile'), getDbData('financial_years')]);
      const financialYears = (Array.isArray(years) ? years : []).filter(row => row.status === 'open' && !row.isClosed)
        .map(row => ({ startDate: String(row.startDate).slice(0, 10), endDate: String(row.endDate).slice(0, 10) }))
        .sort((a, b) => a.startDate.localeCompare(b.startDate) || a.endDate.localeCompare(b.endDate));
      return [kind, [{ id: 'profile', name: profile?.storeName || profile?.store_name || 'کسب‌وکار',
        currency: profile?.currency || '', financialYears }]];
    }
    const raw = await getDbData(kind, { skipChildHydration: true });
    const rows = (Array.isArray(raw) ? raw : []).filter(active);
    if (kind === 'persons') {
      return [kind, sorted(rows.filter(row => !isDeletedPerson(row) && !isInactivePerson(row)).map(row => ({
        ...selected(row), name: row.name || row.companyName || [row.firstName, row.lastName].filter(Boolean).join(' ') || String(row.id),
        code: String(row.personCode || row.accountingCode || ''),
      })))];
    }
    if (kind === 'products') {
      return [kind, sorted(rows.filter(row => typeof row.unit === 'string' && row.unit.trim()).map(row => {
        const units = [{ name: row.unit, factor: 1 }];
        const ratio = Number(row.unitRatio);
        if (row.secondaryUnit && row.secondaryUnit !== row.unit && Number.isFinite(ratio) && ratio > 0) {
          units.push({ name: row.secondaryUnit, factor: getUnitRatioDirection(row) === 'main_to_secondary' ? 1 / ratio : ratio });
        }
        const priceFields = {
          ...(permitted(user, 'sale') ? { salePrice: Number(row.salePrice ?? row.price ?? 0) } : {}),
          ...(permitted(user, 'purchase') ? { purchasePrice: Number(row.purchasePrice ?? 0) } : {}),
        };
        return { ...selected(row), code: String(row.code || ''), barcode: String(row.barcode || ''), units,
          type: String(row.type || 'product'), categoryId: String(row.categoryId || ''), category: String(row.category || ''),
          ...priceFields, taxPercent: Number(row.taxPercent || 0) };
      }))];
    }
    return [kind, sorted(rows.map(row => ({ ...selected(row), code: String(row.code || '') })))];
  }))) as Record<string, Row[]>;
}

function guard(req: Request, res: Response, next: NextFunction, action: () => Promise<unknown>) {
  res.set('Cache-Control', 'no-store');
  void action().catch(error => {
    if (error instanceof MobileContractError) {
      res.status(error.status).json({ code: error.code, error: error.message, current: error.current });
    } else if (['42P01', '08000', '08006', '57P01'].includes(error?.code)) {
      res.status(503).json({ code: 'MOBILE_STORAGE_UNAVAILABLE', error: 'ذخیره‌سازی همراه در دسترس نیست.' });
    } else next(error);
  });
}

mobileV2Router.get('/checks/:direction', (req, res, next) => guard(req, res, next, async () => {
  const direction = req.params.direction;
  if (direction !== 'received' && direction !== 'issued') {
    return res.status(400).json({ error: 'نوع چک نامعتبر است.' });
  }
  const user = await workspaceUser(req);
  if (!user) return res.sendStatus(401);
  if (!hasPagePermission(user, direction === 'received' ? 'received_checks_page' : 'issued_checks_page')) {
    return res.status(403).json({ error: 'مجوز مشاهدهٔ این فهرست چک را ندارید.' });
  }
  const received = direction === 'received';
  const loadRows = async (table: string): Promise<Row[]> => {
    const data = await getDbData(table, { skipChildHydration: true });
    return Array.isArray(data) ? data.filter(row => row?.id != null && !row.isDeleted && !row.deletedAt && !row.deleted_at) : [];
  };
  const [checks, persons, accounts, books, profile] = await Promise.all([
    loadRows(received ? 'received_checks' : 'issued_checks'), loadRows('persons'),
    received ? Promise.resolve([]) : loadRows('accounts'),
    received ? Promise.resolve([]) : loadRows('checkbooks'), getDbData('company_profile'),
  ]);
  const byId = (rows: Row[]) => new Map(rows.map(row => [String(row.id), row]));
  const peopleById = byId(persons);
  const accountsById = byId(accounts);
  const booksById = byId(books);
  const rows = checks.filter(check => check.status !== 'blank' && (received || Number(check.amount || 0) > 0)).map(check => {
    const party = peopleById.get(String(received ? (check.payerId ?? check.payer_id) : (check.payeeId ?? check.payee_id)));
    const book = booksById.get(String(check.checkbookId ?? check.checkbook_id));
    const account = accountsById.get(String(check.bankAccountId ?? check.bank_account_id ?? book?.accountId));
    const approval = String(check.approvalStatus ?? check.approval_status ?? '');
    return {
      id: String(check.id), number: String(check.checkNumber ?? check.check_number ?? ''),
      sayadId: String(check.sayadId ?? check.sayad_id ?? ''),
      amount: String(check.amount ?? ''), currency: String(check.currency || profile?.currency || ''),
      dueDate: String(check.dueDate ?? check.due_date ?? ''),
      status: String(check.status ?? ''),
      party: String(party?.name || party?.companyName || (received ? check.payerName : check.payeeName) || ''),
      bank: String(check.bankName || book?.bankName || account?.bankName || ''),
      version: Number(check.version ?? 1), approval,
      partyId: String(party?.id ?? ''),
      transitions: ['pending_approval', 'rejected'].includes(approval) ? [] :
        getCheckTransitions(direction, String(check.status ?? ''), isDigitalCheck(check, book)),
    };
  });
  return res.json({ userId: String(user.id), storeId: storeContext.getStore() ?? 'default', direction, rows });
}));

mobileV2Router.get('/reference-data', (req, res, next) => guard(req, res, next, async () => {
  const user = await workspaceUser(req);
  if (!user) return res.sendStatus(401);
  const kind = typeof req.query.kind === 'string' ? req.query.kind : '';
  if (!Object.hasOwn(forEachKind, kind)) return res.status(400).json({ error: 'نوع مرجع نامعتبر است.' });
  if (!forEachKind[kind](user)) return res.status(403).json({ error: 'مجوز خواندن این مرجع را ندارید.' });
  const limit = Number(req.query.limit ?? 100);
  if (!Number.isSafeInteger(limit) || limit < 1 || limit > 200) return res.status(400).json({ error: 'حد صفحه نامعتبر است.' });
  const storeId = storeContext.getStore() ?? 'default';
  const userId = String(user.id);
  const snapshot = await referenceSnapshot(user);
  const snapshotVersion = digest([storeId, userId, canonical(snapshot)]);
  let offset = 0;
  if (req.query.cursor != null) {
    const cursor = typeof req.query.cursor === 'string' ? /^([a-f0-9]{64})\.([a-z_]+)\.(\d{1,8})$/.exec(req.query.cursor) : null;
    if (!cursor || cursor[2] !== kind) return res.status(400).json({ error: 'نشانگر صفحه نامعتبر است.' });
    if (cursor[1] !== snapshotVersion) throw stale();
    offset = Number(cursor[3]);
  }
  const records = snapshot[kind];
  return res.json({
    userId, storeId, snapshotVersion, items: records.slice(offset, offset + limit),
    nextCursor: offset + limit < records.length ? `${snapshotVersion}.${kind}.${offset + limit}` : null,
  });
}));

mobileV2Router.post('/products', (req, res, next) => guard(req, res, next, async () => {
  const user = await workspaceUser(req);
  if (!user || !hasPagePermission(user, 'products') || !permitted(user, 'sale') ||
      ['viewer', 'guest', 'customer'].includes(user.role)) {
    return res.status(user ? 403 : 401).json({ error: 'مجوز ثبت کالا در فروش همراه را ندارید.' });
  }
  const body = req.body as Row;
  const input = (key: string) => typeof body?.[key] === 'string' ? body[key].trim() : '';
  const id = input('id'), name = input('name'), code = input('code'), barcode = input('barcode'), unit = input('unit');
  const price = body?.salePrice;
  if (!/^p-mobile-[0-9a-f]{32}$/.test(id) || !name || name.length > 200 || !code || code.length > 64 ||
      barcode.length > 64 || !unit || unit.length > 32 || typeof price !== 'number' ||
      !Number.isFinite(price) || price < 0 || price >= 1e14) {
    return res.status(422).json({ error: 'نام، کد، واحد یا قیمت کالا معتبر نیست.' });
  }
  const result = await commitRows(['products'], data => {
    const products = data.products || [];
    const previous = products.find(row => String(row.id) === id);
    if (previous) {
      if (!active(previous) || previous.name !== name || previous.code !== code ||
          String(previous.barcode || '') !== barcode || previous.unit !== unit ||
          Number(previous.salePrice ?? previous.price) !== price) {
        throw new MobileContractError(409, 'PRODUCT_CHANGED', 'این شناسه به کالای دیگری تعلق دارد.');
      }
      return { result: 200, changes: [] };
    }
    if (products.some(row => active(row) && (String(row.code || '').toLowerCase() === code.toLowerCase() ||
        (barcode && String(row.barcode || '') === barcode)))) {
      throw new MobileContractError(409, 'PRODUCT_DUPLICATE', 'کد یا بارکد کالا قبلاً ثبت شده است.');
    }
    const now = Date.now();
    return { result: 201, changes: [{ table: 'products', row: { id, name, code, barcode, unit, type: 'product',
      isActive: true, salePrice: price, price, initialStock: 0, stock: 0, createdAt: now, updatedAt: now } }] };
  });
  return res.status(result).json({ userId: String(user.id), storeId: storeContext.getStore() ?? 'default',
    product: { id, name, code, barcode, salePrice: price, units: [{ name: unit, factor: 1 }] } });
}));

function saveDraft(req: Request, res: Response, next: NextFunction) {
  guard(req, res, next, async () => {
    const user = await workspaceUser(req);
    if (!user) return res.sendStatus(401);
    const operation = req.get('x-offline-operation');
    const body = req.body as Row;
    if (!operation || operation !== body?.operationId || req.get('x-offline-user') !== String(user.id)) {
      return res.status(400).json({ error: 'شناسه یا مالک عملیات با درخواست هم‌خوانی ندارد.' });
    }
    const type = body?.type;
    if (type !== 'sale' && type !== 'purchase') return res.status(422).json({ error: 'نوع پیش‌نویس معتبر نیست.' });
    if (!permitted(user, type)) return res.status(403).json({ error: 'مجوز ذخیرهٔ این پیش‌نویس را ندارید.' });
    const table = draftTables(type);
    const profile = await getDbData('company_profile');
    const names = [table.headers, table.items, 'invoices', 'invoice_items', operationTable,
      'products', 'persons', 'warehouses', 'financial_years'];
    const store = storeContext.getStore() ?? 'default';
    const result = await commitRows(names, data => planDraft({
      ...data, company_profile: [profile],
      persons: (data.persons || []).filter(row => !isDeletedPerson(row) && !isInactivePerson(row)),
    }, body, String(user.id), typeof req.params.id === 'string' ? req.params.id : null, store, product => getUnitRatioDirection(product)));
    return res.set('X-Offline-Ack', operation).status(result.status).json({ data: result.data });
  });
}

mobileV2Router.post('/invoice-drafts', saveDraft);
mobileV2Router.patch('/invoice-drafts/:id', saveDraft);

mobileV2Router.get('/invoice-drafts/:id', (req, res, next) => guard(req, res, next, async () => {
  const user = await workspaceUser(req);
  if (!user) return res.sendStatus(401);
  const type = req.query.type;
  if (type !== 'sale' && type !== 'purchase') return res.status(400).json({ error: 'نوع پیش‌نویس معتبر نیست.' });
  if (!permitted(user, type)) return res.status(403).json({ error: 'مجوز خواندن این پیش‌نویس را ندارید.' });
  const table = draftTables(type);
  const [headers, items] = await Promise.all([getDbData(table.headers, { skipChildHydration: true }), getDbData(table.items)]);
  const result = readDraft({ [table.headers]: headers, [table.items]: items }, type, String(req.params.id));
  return result ? res.json({ data: result }) : res.status(404).json({ error: 'پیش‌نویس پیدا نشد.' });
}));

mobileV2Router.get('/operations/:id', (req, res, next) => guard(req, res, next, async () => {
  const user = await workspaceUser(req);
  if (!user) return res.sendStatus(401);
  if (typeof req.params.id !== 'string' || !/^[0-9a-f]{32}$/.test(req.params.id)) return res.status(400).json({ error: 'شناسهٔ عملیات معتبر نیست.' });
  const store = storeContext.getStore() ?? 'default';
  const id = digest([store, String(user.id), req.params.id]);
  const pool = getActivePgPool();
  const result = pool
    ? (await pool.query('SELECT result_json FROM mobile_invoice_draft_operations WHERE id = $1', [id])).rows[0]
    : ((await getDbData(operationTable) || []) as Row[]).find(row => row.id === id);
  if (!result) return res.status(404).json({ error: 'نتیجهٔ ثبت پیدا نشد.' });
  const data = JSON.parse(result.result_json);
  if (!permitted(user, data.type)) return res.status(403).json({ error: 'مجوز خواندن نتیجه را ندارید.' });
  return res.set('X-Offline-Ack', req.params.id).json({ data });
}));

