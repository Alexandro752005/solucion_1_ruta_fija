import { ChangeDetectionStrategy, Component, input, output } from '@angular/core';
import { ModalComponent } from '../ui/modal.component';
import { COMMERCIAL_PLANS, whatsappHref } from './commercial-contact';

@Component({
  selector: 'rf-upgrade-plans',
  imports: [ModalComponent],
  templateUrl: './upgrade-plans.component.html',
  styleUrl: './upgrade-plans.component.scss',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class UpgradePlansComponent {
  readonly open = input(false);
  readonly closed = output<void>();
  readonly plans = COMMERCIAL_PLANS;

  whatsappUrl(message: string): string {
    return whatsappHref(message);
  }
}
