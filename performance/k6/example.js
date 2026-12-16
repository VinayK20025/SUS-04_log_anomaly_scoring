import http from 'k6/http';
import { check } from 'k6';

export const options = {
  vus: Number(__ENV.VUS || 5),
  duration: __ENV.DURATION || '30s',
  thresholds: {
    checks: ['rate>0.99'],
    http_req_failed: ['rate<0.01'],
    http_req_duration: ['p(95)<1000'],
  },
};

const baseUrl = (__ENV.BASE_URL || 'http://gateway-service:8080').replace(/\/$/, '');

export default function () {
  const response = http.get(`${baseUrl}/api/services/checkout/overview`);
  check(response, {
    'status is 200': (res) => res.status === 200,
    'checkout baseline returned': (res) => res.status === 200 && res.json('baseline.serviceId') === 'checkout',
  });
}
