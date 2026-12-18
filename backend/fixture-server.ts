// Run from a fresh isolated fixture directory containing the ERP source and dependencies.
import express from 'express';
import cookieParser from 'cookie-parser';
import { createHash } from 'node:crypto';
import { existsSync, readFileSync, writeFileSync } from 'node:fs';
import { authMiddleware } from './src/middleware/auth.middleware';
import { storeContextMiddleware } from './src/middleware/store-context.middleware';
import { offlineMutationReceipt } from './src/middleware/offlineMutationReceipt';
import authRoutes from './src/routes/auth.routes';
import databaseRoutes from './src/routes/database.routes';
import dataRoutes from './src/routes/data.routes';
import reportsRoutes from './src/routes/reports.routes';
import { mobileRouter } from './src/routes/mobile.routes';
import { guardMobileStore, mobileV2Router } from './src/routes/mobileV2.routes';

if (process.env.TARAZ_FIXTURE !== '1' || existsSync('data.json')) {
  throw new Error('Use TARAZ_FIXTURE=1 in a fresh fixture directory without data.json.');
}
process.env.TARAZ_MOBILE_STORE_MEMBERS = JSON.stringify({
  'integration-user': ['default'], 'fixture-viewer': ['default'], 'fixture-seller': ['default'], 'fixture-products': ['default'],
});
writeFileSync('data.json', JSON.stringify({
  users: [{ id: 'integration-user', username: 'fixture', password: 'fixture', role: 'admin', isActive: true },
    { id: 'fixture-viewer', username: 'fixture-viewer', password: 'fixture', role: 'viewer', isActive: true,
      customPermissionsEnabled: true, allowedTabs: ['received_checks_page'] },
    { id: 'fixture-seller', username: 'fixture-seller', password: 'fixture', role: 'cashier', isActive: true,
      customPermissionsEnabled: true, allowedTabs: ['create_sale', 'products', 'person_profile'] },
    { id: 'fixture-products', username: 'fixture-products', password: 'fixture', role: 'warehouseman', isActive: true,
      customPermissionsEnabled: true, allowedTabs: ['products'] }],
  company_profile: { storeName: 'کسب‌وکار آزمایشی', currency: 'تومان' },
  financial_years: [{ id: 'y', status: 'open', startDate: '2026-01-01', endDate: '2026-12-31' }],
  cashboxes: [{ id: 'cash', name: 'صندوق آزمایشی', balance: 500, accountingCode: '110101' }],
  accounts: [{ id: 'bank', name: 'بانک آزمایشی', bankName: 'بانک آزمایشی', balance: 500, accountingCode: '110201' }],
  warehouses: [{ id: 'w1', name: 'انبار آزمایشی', isActive: true }],
  product_categories: [{ id: 'cat1', name: 'گروه آزمایشی', code: '01' }],
  products: [{ id: 'k1', name: 'کالای آزمایشی', code: 'FIX-001', barcode: '6200000', unit: 'عدد', secondaryUnit: 'کارتن',
    unitRatio: 24, unitRatioDirection: 'secondary_to_main', price: 2500, salePrice: 2500, initialStock: 100, warehouseId: 'w1' }],
  warehouse_stocks: [{ id: 'k1_w1', productId: 'k1', warehouseId: 'w1', physicalStock: 100, availableStock: 100, reservedStock: 0 }],
  stocktakings: [
    { id: '10000', date: '2026-12-06', warehouseId: 'w1', fiscalYearId: 'y', status: 'in_progress', version: 1 },
    { id: '10001', date: '2026-12-06', warehouseId: 'w1', fiscalYearId: 'y', status: 'applied', version: 2 },
    { id: '10002', date: '2026-12-06', warehouseId: 'w1', fiscalYearId: 'y', status: 'pending', version: 1 },
  ],
  stocktaking_items: [{ id: 'st-1', stocktakingId: '10000', stocktaking_id: '10000', productId: 'k1',
    productName: 'کالای آزمایشی', expectedStock: 100, countedStock: 100, unit: 'عدد', unitPrice: 2500 }],
  person_roles: [{ id: 'customer', name: 'مشتری', code: '10' }],
  person_groups: [],
  received_checks: [
    { id: 'received-1', checkNumber: '10025', sayadId: '0123456789012345', payerName: 'رضا آزمایشی',
      bankName: 'بانک نمونه', amount: 125000, status: 'received', dueDate: '2026-12-10' },
    { id: 'received-passed', checkNumber: '10026', bankName: 'بانک نمونه',
      amount: 150000, status: 'cashed', dueDate: '2026-12-08' },
    { id: 'received-cancelled', checkNumber: '10027', bankName: 'بانک نمونه',
      amount: 175000, status: 'cancelled', dueDate: '2026-12-09' },
    { id: 'received-deleted', amount: 5, status: 'received', isDeleted: true },
  ],
  issued_checks: [
    { id: 'issued-1', checkNumber: '20037', payeeName: 'شرکت نمونه', bankAccountId: 'bank',
      amount: 480000, status: 'bounced', dueDate: '2026-12-20' },
    { id: 'blank-leaf', checkNumber: '20038', status: 'blank' },
  ],
}), { flag: 'wx' });

const app = express();
app.disable('x-powered-by');
app.use(express.json(), cookieParser());
app.get('/api/health', (_req, res) => res.json({ status: 'ok' }));
let receiptRepliesLost = 0;
let checkRepliesLost = 0;
const receiptWires: string[] = [];
app.get('/fixture-state', (_req, res) => {
  const state = JSON.parse(readFileSync('data.json', 'utf8'));
  const financialTables = ['accounts', 'cashboxes', 'persons', 'transactions', 'receipt_transactions',
    'payment_transactions', 'accounting_documents', 'product_price_history',
    'sales_invoice_payments', 'purchase_invoice_payments', 'inventory_transactions'];
  const stockBalances = (state.warehouse_stocks || []).map(({ id, physicalStock, reservedStock, availableStock }: any) =>
    [id, Number(physicalStock || 0), Number(reservedStock || 0), Number(availableStock || 0)])
    .filter((row: any[]) => row.slice(1).some(value => value !== 0)).sort();
  res.json({
    persons: state.persons?.length || 0,
    receipts: state.receipt_transactions?.length || 0,
    invoices: state.sales_invoices?.length || 0,
    invoiceStatus: state.sales_invoices?.[0]?.status,
    postedSales: (state.sales_invoices || []).filter((row: any) => row.status === 'final').map((row: any) => ({
      id: row.id, totalAmount: row.totalAmount, assignedJournal: (state.accounting_documents || [])
        .some((doc: any) => doc.sourceId === row.id && doc.sourceType === 'invoice_sale' && doc.status === 'approved'),
    })),
    stockRows: state.warehouse_stocks?.length || 0,
    sampleAvailableStock: (state.warehouse_stocks || []).find((row: any) =>
      row.productId === 'k1' && row.warehouseId === 'w1')?.availableStock,
    nonzeroStockRows: stockBalances.length,
    accountingDocuments: state.accounting_documents?.length || 0,
    financialDigest: createHash('sha256').update(JSON.stringify([
      ...financialTables.map(table => state[table] ?? []), stockBalances,
    ])).digest('hex'),
    receiptRepliesLost, receiptWires, checkRepliesLost,
  });
});
app.use(authMiddleware, guardMobileStore, storeContextMiddleware, offlineMutationReceipt);
app.use((req, res, next) => {
  if (req.method !== 'POST') return next();
  const isReceipt = req.path === '/api/receipts';
  const dropFirstCheckReply = process.env.TARAZ_FIXTURE_LEGACY_CHECKS === '1' &&
    /^\/api\/checks\/(issued|received)\/[^/]+\/status$/.test(req.path);
  if (!isReceipt && !dropFirstCheckReply) return next();
  if (isReceipt) receiptWires.push(JSON.stringify(req.body));
  const send = res.json.bind(res);
  res.json = (value: any) => {
    if (isReceipt && res.statusCode === 201 && receiptRepliesLost === 0) {
      // The route has already committed. Close the connection before sending any bytes.
      receiptRepliesLost++;
      req.socket.destroy();
    } else if (dropFirstCheckReply && res.statusCode === 200 && checkRepliesLost === 0) {
      checkRepliesLost++;
      req.socket.destroy();
    }
    // Let Express finish the response lifecycle so the ERP releases its write guard.
    return send(value);
  };
  return next();
});
app.use(authRoutes, databaseRoutes, dataRoutes, reportsRoutes);
app.use('/api/v1/mobile', mobileRouter);
if (process.env.TARAZ_FIXTURE_LEGACY_SALE === '1') {
  app.get('/api/v2/mobile/reference-data', (_req, res) => res.status(404).json({ error: 'Not found' }));
}
if (process.env.TARAZ_FIXTURE_LEGACY_CHECKS === '1') {
  app.get('/api/v2/mobile/checks/:direction', (req, res) => {
    if (req.params.direction === 'issued') return res.type('html').send('<html><body>تراز</body></html>');
    return res.status(404).json({ error: 'Not found' });
  });
}
app.use('/api/v2/mobile', mobileV2Router);
app.use((error: any, _req: any, res: any, _next: any) => res.status(error?.status || 500).json({ error: error.message }));
app.listen(Number(process.env.TARAZ_FIXTURE_PORT || 18745), '127.0.0.1', () => console.log('Taraz fixture ready'));

