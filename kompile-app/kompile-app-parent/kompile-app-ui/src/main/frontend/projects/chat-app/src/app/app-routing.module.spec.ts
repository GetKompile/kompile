/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { describeRouteTable } from '@shared/testing/route-table-harness';
import { routes } from './app-routing.module';
import { productChatRouteGuard } from './components/product-chat/product-chat-context.service';

describeRouteTable('chat-app', routes, {
  declared: ['/chat', '/chat/demo-chat-1', '/share/shr_demo_1', '/single-chat', '/single-chat/demo-chat-1', '/play', '/project', '/insights', '/processes', '/logs', '/sources', '/integrations', '/channels', '/evals', '/models', '/storage', '/settings'],
  redirects: { '/workspace': '/chat', '/c/demo-chat-1': '/chat/demo-chat-1' },
  fallback: '/chat',
  // Crawl-manager, Contextual Intelligence, and admin surfaces. Chat stays strictly agnostic chat.
  foreign: ['/crawl', '/data', '/developer', '/agents', '/enforcer',
            '/graph', '/fact-sheets', '/knowledge', '/knowledge-graph', '/grounding', '/graph-simulator']
}, [{ provide: productChatRouteGuard, useValue: () => true }]);

describe('chat product route policy wiring', () => {
  it('guards every real chat-persona component route', () => {
    for (const route of routes.filter(value => value.component)) {
      expect(route.canActivate).withContext(route.path || '').toContain(productChatRouteGuard);
    }
  });
});
