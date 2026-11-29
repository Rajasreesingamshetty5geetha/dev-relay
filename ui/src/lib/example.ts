import { ENGINE_MOCK_URL } from './config';

const MOCK = ENGINE_MOCK_URL;

export const ORDER_PROCESSING_EXAMPLE = {
  name: 'order-processing',
  trigger: { type: 'webhook', idempotencyKey: '$.orderId' },
  steps: [
    {
      id: 'payment',
      method: 'POST',
      url: `${MOCK}/payments/charge`,
      headers: { Authorization: 'Bearer {{secrets.PAYMENT_KEY}}' },
      body: { orderId: '{{trigger.orderId}}', amount: '{{trigger.amount}}' },
      timeoutMs: 3000,
      expect: [200, 201],
      retry: { maxAttempts: 4, backoff: 'EXPONENTIAL', initialMs: 2000, maxMs: 15000, jitter: true },
      safeToRetry: true,
      critical: true,
      compensate: {
        method: 'POST',
        url: `${MOCK}/payments/refund`,
        body: { paymentId: '{{steps.payment.body.paymentId}}' },
      },
    },
    {
      id: 'inventory',
      method: 'POST',
      url: `${MOCK}/inventory/reserve`,
      body: { orderId: '{{trigger.orderId}}' },
      timeoutMs: 3000,
      expect: [200, 201],
      retry: { maxAttempts: 4, backoff: 'EXPONENTIAL', initialMs: 1000, maxMs: 10000, jitter: true },
      safeToRetry: true,
      critical: true,
      compensate: {
        method: 'POST',
        url: `${MOCK}/inventory/release`,
        body: { reservationId: '{{steps.inventory.body.reservationId}}' },
      },
    },
    {
      id: 'shipping',
      method: 'POST',
      url: `${MOCK}/shipping/create`,
      body: { orderId: '{{trigger.orderId}}' },
      expect: [200, 201],
      critical: true,
    },
    {
      id: 'email',
      method: 'POST',
      url: `${MOCK}/email/send`,
      body: { to: '{{trigger.email}}', subject: 'Order {{trigger.orderId}} confirmed' },
      expect: [202],
      critical: false,
    },
  ],
};

export const SAMPLE_TRIGGER = { orderId: 'ord-1001', amount: 49.99, email: 'buyer@example.com' };
