import { ChangeDetectionStrategy, Component, output } from '@angular/core';
import { TopbarIconComponent } from '../../layout/topbar/topbar-icon.component';

@Component({
  selector: 'rf-upgrade-trigger',
  imports: [TopbarIconComponent],
  template: '<button id="topbar-upgrade-trigger" type="button" aria-haspopup="dialog" (click)="selected.emit()"><rf-topbar-icon name="organization" /><span>Mejorar</span></button>',
  styles: ':host{display:inline-flex}button{display:inline-flex;min-height:44px;align-items:center;justify-content:center;flex:none;padding:8px 12px;border:1px solid #f3c75f;border-radius:12px;background:#fffbeb;color:#854d0e;font:inherit;font-weight:700;gap:7px;cursor:pointer}button:hover{background:#fef3c7}button:focus-visible{outline:3px solid #1d4ed8;outline-offset:3px}rf-topbar-icon{width:17px;height:17px}@media(max-width:480px){button{width:44px;padding:0}span{position:absolute;width:1px;height:1px;padding:0;margin:-1px;overflow:hidden;clip:rect(0,0,0,0);white-space:nowrap;border:0}}',
  changeDetection: ChangeDetectionStrategy.OnPush,
})
export class UpgradeTriggerComponent {
  readonly selected = output<void>();
}

\n