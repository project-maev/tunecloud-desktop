// Mac: программа без подписи Apple (99 $/год — после дохода, решение владельца 22.12). Чтобы Mac писал обычное «не удалось проверить
// разработчика» с кнопкой «Всё равно открыть», а НЕ «программа повреждена» (так бывает с неподписанной сборкой на Apple Silicon),
// подписываем её «сами собой» (ad-hoc) — как Sunnify/Arroxy у владельца. Ключей и сертификатов тут нет.
const { execFileSync } = require("node:child_process");
const path = require("node:path");

exports.default = async function adhocSign(ctx) {
  if (ctx.electronPlatformName !== "darwin") return;
  const app = path.join(ctx.appOutDir, `${ctx.packager.appInfo.productFilename}.app`);
  execFileSync("codesign", ["--force", "--deep", "--sign", "-", app], { stdio: "inherit" });
  execFileSync("codesign", ["--verify", "--deep", "--strict", app], { stdio: "inherit" });
};
