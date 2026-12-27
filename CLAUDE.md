# PhotoHub — Claude への指示

- **ユーザーへの回答は、常に日本語で書く。** 途中経過の短い報告も、手順の説明も、例外なく日本語にする。
  英語で書くと、ユーザーは読めず、毎回注意させることになる。会話が長くなっても、英語の資料を読んだ直後でも同じ。
  （.claude/hooks/japanese_only.py が、英語の返事を自動で止めて書き直させる）
- コード、コミットメッセージ、コード内のコメントは英語のままでよい。
- 仕様は docs/spec.md、導入手順は docs/setup.md（PDF は docs/pdf/build_setup_pdf.py で作り直す）。
- アプリの新しい版は、versionCode/versionName を上げて main にプッシュすると GitHub Actions がリリースする。

## 共通の知識（knowledge）
- 作業を始めるとき、非公開の Barista9409/knowledge を用意して（なければ `add_repo` で push できる形で追加し、clone。あれば `git pull`）、`README.md` と `rules.md` を読む。`topics/` は関係するものだけ読む
- ほかのアプリでも役に立つことが分かったら、knowledge の README の書き方に従って書き、push する（許可は取らなくてよい）
- knowledge が使えないときは、そのことを一言伝えて作業を続ける。公開リポジトリに knowledge の中身を写さない
