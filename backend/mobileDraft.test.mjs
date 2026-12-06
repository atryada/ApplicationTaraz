import test from 'node:test';
import assert from 'node:assert/strict';
import { operationTable, planDraft } from './mobileDraft.ts';

const body = {
  operationId: 'ab'.repeat(16), type: 'sale', personId: 'p1', warehouseId: 'w1', date: '2026-12-06',
  items: [{ productId: 'k1', selectedUnit: 'بسته', quantity: 2, unitPrice: 100000, discountPercent: 10, taxPercent: 9 }],
};

function fixture() {
  return {
    company_profile: [{ currency: 'تومان' }],
    persons: [{ id: 'p1', name: 'مشتری' }],
    warehouses: [{ id: 'w1' }],
    products: [{ id: 'k1', name: 'کالا', unit: 'عدد', secondaryUnit: 'بسته', unitRatio: 12 }],
    financial_years: [{ id: 'y', status: 'open', startDate: '2026-01-01', endDate: '2026-12-31' }],
    transactions: [{ id: 't' }], accounting_documents: [{ id: 'a' }], accounts: [{ id: 'b', balance: 42 }],
    warehouse_stocks: [{ id: 'w', quantity: 42 }], product_price_history: [],
  };
}

function apply(data, changes) {
  for (const { table, row, remove } of changes) {
    const rows = new Map((data[table] || []).map(x => [x.id, x]));
    if (remove) rows.delete(row.id);
    else rows.set(row.id, row);
    data[table] = [...rows.values()];
  }
}

const prepare = (data, input, id = null, user = 'u1', store = 's1') =>
  planDraft(data, input, user, id, store, () => 'secondary_to_main');

test('writes a draft and acknowledgement together with no financial or stock mutations', () => {
  const data = fixture();
  const first = prepare(data, body);
  assert.equal(first.result.status, 201);
  assert.equal(first.result.data.status, 'draft');
  assert.equal(first.result.data.totalAmount, 196200);
  assert.equal(first.changes.find(x => x.table === 'sales_invoice_items').row.baseQuantity, 24);
  assert.deepEqual(new Set(first.changes.map(x => x.table)),
    new Set(['sales_invoices', 'sales_invoice_items', 'invoices', 'invoice_items', operationTable]));
  apply(data, first.changes);
  const retry = prepare(data, { ...body, items: body.items.map(row => ({ ...row })) });
  assert.equal(retry.result.status, 200);
  assert.deepEqual(retry.result.data, first.result.data);
  assert.equal(retry.changes.length, 0);
  assert.equal(data.invoices.length, 1);
  assert.throws(() => prepare(data, { ...body, items: [{ ...body.items[0], quantity: 3 }] }),
    { code: 'OPERATION_MISMATCH' });
});

test('allows an in-version edit and rejects changed or finalized ERP versions', () => {
  const data = fixture();
  const first = prepare(data, body);
  apply(data, first.changes);
  const id = first.result.data.id;
  const newInput = { ...body, operationId: 'cd'.repeat(16), version: 1 };
  const edited = prepare(data, newInput, id);
  apply(data, edited.changes);
  assert.equal(data.invoices[0].version, 2);
  assert.equal(data.invoice_items.length, 1);
  assert.equal(prepare(data, newInput, id).changes.length, 0);
  const next = { ...newInput, operationId: 'ef'.repeat(16), version: 2 };
  data.invoices[0] = { ...data.invoices[0], description: 'ویرایش از وب' };
  assert.throws(() => prepare(data, next, id), { code: 'DRAFT_CONFLICT' });
  data.invoices[0] = { ...data.invoices[0], status: 'final', isDraft: false };
  assert.throws(() => prepare(data, next, id), error => error.code === 'DRAFT_CONFLICT' && error.current.status === 'final');
  assert.equal(data.invoices[0].status, 'final');
});

test('maps purchases and handles decimal quantities through one rounded total', () => {
  const input = { ...body, type: 'purchase', items: [{ ...body.items[0], quantity: 0.125, unitPrice: 2.45 }] };
  const result = prepare(fixture(), input);
  assert.equal(result.result.data.totalAmount, 0.300431);
  const invoice = result.changes.find(change => change.table === 'purchase_invoices').row;
  assert.equal(invoice.supplierId, 'p1');
  assert.equal(invoice.paidAmount, 0);
  assert.throws(() => prepare(fixture(), { ...body, date: '2026-02-31' }), { code: 'INVALID_DRAFT' });
  assert.throws(() => prepare(fixture(), { ...body, items: [{ ...body.items[0], selectedUnit: 'نامعتبر' }] }),
    { code: 'INVALID_DRAFT' });
});

