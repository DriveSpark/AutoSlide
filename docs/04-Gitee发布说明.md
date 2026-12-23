# Gitee 同步与更新源说明

App 的「检查更新」现在同时支持 **GitHub Releases** 和 **Gitee Releases**，按网络情况自动选择。

## 1. 代码里配置 Gitee 仓库

打开 `AutoSlideApp/app/src/main/java/com/ttxz/autoslide/core/UpdateManager.kt`：

```kotlin
private const val GITHUB_REPO = "DriveSpark/AutoSlide"
private const val GITEE_REPO = "DriveSpark/AutoSlide"
```

如果 Gitee 用户名不是 `DriveSpark`，把 `GITEE_REPO` 改成实际的 `用户名/仓库名`（例如 `ttxz/AutoSlide`），重新打包即可。

## 2. 选择更新源的规则

检查更新时会**并发**请求两边接口（连接超时 5 秒 / 读取超时 6 秒）：

1. 只有一边成功：直接使用成功的一边；
2. 两边都成功但版本不同：取版本号更高的一边（避免 Gitee 同步滞后漏掉新版）；
3. 两边都成功且版本相同：取响应更快的一边（国内通常 Gitee，海外通常 GitHub）；
4. 两边都失败：提示失败原因（同时带上 GitHub 和 Gitee 的错误）；
5. 通知/更新弹窗会显示本次命中的「下载源：Gitee / GitHub」。

### 接口差异（重要）

- GitHub：`GET https://api.github.com/repos/{owner}/{repo}/releases/latest`，APK 在 `assets` 里。
- Gitee：`GET https://gitee.com/api/v5/repos/{owner}/{repo}/releases/latest` 可以匿名读取；但 **Release 的 APK 需要作为「附件」上传**，`assets` 里通常只有源码 zip/tar.gz，所以 App 拿到 release id 后还会请求：
  `GET https://gitee.com/api/v5/repos/{owner}/{repo}/releases/{release_id}/attach_files?per_page=100`
  从附件里找 `*-release.apk`。
- 因此只建 Gitee Release、不传 APK 附件是不行的，App 会判定该源没有安装包并回退到另一边。

## 3. 把仓库推到 Gitee

先在 Gitee 创建公开仓库（路径与上一步 `GITEE_REPO` 一致），然后本地添加 remote 推送：

```powershell
git remote add gitee git@gitee.com:你的Gitee用户名/AutoSlide.git
git push gitee main
git push gitee --tags
```

> 建议每次发版后同时推 `main` 和 tag 到 GitHub 与 Gitee；只推代码不建 Release 也不影响 App 检查（Gitee 源会自动失败并回退 GitHub）。

## 4. 在 Gitee 创建 Release 并上传 APK

需要 Gitee 私人令牌（设置 → 安全设置 → 私人令牌，勾选 `projects` 相关权限），通过环境变量传入，**不要把 token 写进仓库**。

### 方式 A：网页手动（最简单）

Gitee 仓库页 → 「发行版」→「新建发行版」：

1. 标签选择已推送的 tag（如 `v1.0.14`）；
2. 标题、说明填版本更新内容；
3. 在「附件」里上传 `dist/AutoSlide-v1.0.14-b114-release.apk`。

### 方式 B：命令行 / PowerShell（API）

```powershell
$env:GITEE_TOKEN = "你的Gitee私人令牌"
$owner = "你的Gitee用户名"
$repo  = "AutoSlide"
$tag   = "v1.0.14"
$apk   = "E:\05.workspace\TTXZ\AutoSlide\dist\AutoSlide-v1.0.14-b114-release.apk"

# 1) 创建 Release（返回 JSON 里的 id 就是 release_id）
$release = Invoke-RestMethod -Method Post `
  -Uri "https://gitee.com/api/v5/repos/$owner/$repo/releases" `
  -Body @{
    access_token = $env:GITEE_TOKEN
    tag_name     = $tag
    name         = "AutoSlide $tag"
    body         = "更新说明..."
    prerelease   = "false"
  }
$releaseId = $release.id

# 2) 上传 APK 附件（用 curl.exe 走 multipart/form-data）
curl.exe -s -X POST `
  "https://gitee.com/api/v5/repos/$owner/$repo/releases/$releaseId/attach_files" `
  -F "access_token=$env:GITEE_TOKEN" `
  -F "file=@$apk"
```

### 验证 Gitee 源

```powershell
curl.exe "https://gitee.com/api/v5/repos/你的Gitee用户名/AutoSlide/releases/latest"
curl.exe "https://gitee.com/api/v5/repos/你的Gitee用户名/AutoSlide/releases/RELEASE_ID/attach_files"
```

确认附件里有 APK，且 `browser_download_url` 可以匿名访问下载。

## 5. 每次发版的推荐流程

1. 构建 APK（`:app:distAll`）；
2. GitHub 创建 Release 并上传 APK（现有流程）；
3. Gitee 推送 tag，创建 Release 并上传同一个 APK 附件；
4. 在只连国内网络 / 只连海外网络的设备上分别点「检查更新」，弹窗里应分别显示 `下载源：Gitee` / `下载源：GitHub`。

## 6. 注意

- Gitee 公开仓库创建 Release / 上传附件通常要求账号完成实名认证，且附件有单文件大小限制（当前 APK 约 56MB，正常可上传）。
- 发布前务必确认两边 APK 的 `versionCode` / `versionName` 与 tag 一致；App 优先比较安装包文件名里的 `-b<versionCode>-release.apk`。
- 如果以后 Gitee 仓库是私有的，匿名接口会返回 404/401，需要改成带 token 的方案；目前按公开仓库设计，不内置任何 token。
