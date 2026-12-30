import {
  RADIUS,
  SIZES,
  SPACING,
  THEME_BODY,
  THEME_CAPTION,
  THEME_SECTION,
  ThemeTokens,
  tokensFor
} from '../theme/Tokens';

/**
 * 占位二级页（M3）：工作台四个入口共用，可返回。
 */
@Component
export struct PlaceholderView {
  @Prop title: string = '';
  @Prop desc: string = '';
  @StorageProp('isDark') isDark: boolean = false;

  onBack: () => void = () => {
  };

  private t(): ThemeTokens {
    return tokensFor(this.isDark);
  }

  build() {
    Column({ space: SPACING.s4 }) {
      Row({ space: SPACING.s2 }) {
        Button('‹ 返回')
          .height(36)
          .fontSize(13)
          .fontColor(this.t().signal)
          .backgroundColor(this.t().tint)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.onBack();
          })
        Text(this.title)
          .fontSize(22)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .layoutWeight(1)
          .maxLines(1)
          .textOverflow({ overflow: TextOverflow.Ellipsis })
      }
      .width('100%')

      Column({ space: SPACING.s3 }) {
        Text(this.title)
          .fontSize(THEME_SECTION.size)
          .fontWeight(FontWeight.Bold)
          .fontColor(this.t().ink)
          .width('100%')
        Text(this.desc)
          .fontSize(THEME_BODY.size)
          .fontColor(this.t().muted)
          .lineHeight(THEME_BODY.lineHeight)
          .width('100%')
        Text('此页面为 M3 占位二级页，完整功能在后续里程碑接入；点击左上角或系统返回可回到工作台。')
          .fontSize(THEME_CAPTION.size)
          .fontColor(this.t().muted)
          .lineHeight(THEME_CAPTION.lineHeight)
          .width('100%')
        Button('返回工作台')
          .height(42)
          .fontSize(14)
          .fontColor(this.t().onPrimary)
          .backgroundColor(this.t().primary)
          .borderRadius(RADIUS.control)
          .onClick(() => {
            this.onBack();
          })
      }
      .width('100%')
      .padding(SPACING.s5)
      .backgroundColor(this.t().paper)
      .borderRadius(RADIUS.card)
      .border({ width: SIZES.border, color: this.t().line })
    }
    .width('100%')
    .height('100%')
    .padding(SPACING.s4)
    .backgroundColor(this.t().bg)
  }
}
