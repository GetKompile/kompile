/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

import { Injectable } from '@angular/core';
import { BehaviorSubject, Subject } from 'rxjs';

@Injectable({
  providedIn: 'root'
})
export class MainPanelNavigationService {
  private readonly focusMainPanelSubject = new Subject<void>();
  readonly focusMainPanel$ = this.focusMainPanelSubject.asObservable();

  private readonly mobileChatsOpenSubject = new BehaviorSubject<boolean>(false);
  readonly mobileChatsOpen$ = this.mobileChatsOpenSubject.asObservable();

  get mobileChatsOpen(): boolean {
    return this.mobileChatsOpenSubject.value;
  }

  setMobileChatsOpen(open: boolean): void {
    if (this.mobileChatsOpenSubject.value !== open) {
      this.mobileChatsOpenSubject.next(open);
    }
  }

  toggleMobileChats(): void {
    this.mobileChatsOpenSubject.next(!this.mobileChatsOpenSubject.value);
  }

  requestMainPanelFocus(): void {
    this.focusMainPanelSubject.next();
  }
}
