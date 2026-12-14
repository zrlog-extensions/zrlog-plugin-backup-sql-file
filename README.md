# zrlog-plugin-backup-sql-file

ZrLog 数据库备份插件。支持 MySQL 和 SQLite 的手动备份、定时备份、本地保留、备份密码和私有存储同步。

## 功能

- 手动导出数据库备份文件
- 配置定时备份任务，由插件运行时按计划执行
- 配置备份文件保存目录和保留策略
- 可将新备份同步到已配置的私有存储服务
- 可通过 ZrLog 通知渠道发送备份成功或失败通知
- 默认每天执行备份，并在每周日执行一次隔离恢复演练
- 记录最近备份与恢复验证的文件名、时间和 SHA-256，供在线更新前检查

## SQLite 备份与恢复演练

4.1 的 SQLite 备份支持 SQL 版本 34 和 35。插件用只读连接执行 `VACUUM INTO`，包括 WAL 中已提交的记录。
文件名包含 SHA-256，恢复时需保留原名。未加密的 `.sqlite` 文件可直接用 SQLite 打开。
设置备份密码后，备份任务生成 `.sqlite.encrypted`，使用随机盐、PBKDF2-HMAC-SHA256 和 AES-256-GCM。
单独的“导出未加密副本”不使用备份密码。数据库含账号和站点私有数据，请限制备份目录的访问权限。

恢复演练在独立临时目录校验摘要、数据库完整性、外键和 SQL 版本，核对文章、历史、草稿、评论、用户和站点设置六张表。
恢复接口 `SqliteBackup.restore` 仅接受尚不存在的目标路径，拒绝已有数据库、WAL 和日志文件。
附件、主题文件和插件目录需另行备份。数据库副本只包含库内记录。

## SQLite 与 MySQL 离线整站归档

4.1 提供独立的 Java 命令，适用于默认目录和 SQL 版本 34、35。先停止站点及插件写入，确认
`conf/db.properties` 指向本站的 `conf/zrlog.db` 或单主机 MySQL 数据库。MySQL 导出需要在 PATH 中提供
MySQL 8.4 的 `mysqldump`，并允许客户端以配置的用户连接数据库。在交互终端按提示输入归档密码。
导出文件及恢复目录都必须尚不存在，父目录应已创建且仅供可信用户写入。

```shell
java -cp backup-sql-file.jar com.zrlog.plugin.backup.service.SiteArchive create /srv/blog /backup/blog.zsa
java -cp backup-sql-file.jar com.zrlog.plugin.backup.service.SiteArchive restore /backup/blog.zsa /srv/restored
```

命令保存数据库快照、安装锁、数据库配置以及 `static/attached`、`static/include/templates`、`conf/plugins`
中的普通文件。导出前后对比文件路径与 SHA-256，拒绝符号链接。自定义目录、云端附件、站点运行程序和其他
配置文件需单独迁移。程序不会启动恢复的站点。启动前请核对对外地址、插件可执行权限和外部服务配置。

归档使用随机盐和 PBKDF2-HMAC-SHA256 派生密钥，以 1 MiB 为单位使用 AES-256-GCM 加密并验证顺序与长度。
恢复时先校验清单和文件摘要。SQLite 还校验数据库结构和完整性，随后将副本的 JDBC 地址改为新目录下的绝对路径。
临时文件包含明文，需为目标磁盘预留快照、压缩包和展开文件的空间。请使用受保护的本地磁盘并妥善保管密码。
恢复前会按目标文件系统报告的块大小逐个估算文件占用，无法获取块大小时按字节估算。目录、元数据和其他进程写入也会占用空间。
空间不足时请释放目标磁盘空间，确认目标路径不存在后再重试。原始归档和原站应保留到恢复验证完成。
导出和恢复会在目标旁建立私有暂存目录并持有文件锁。进程异常退出后，目录中可能留有明文。
请在受保护的本地目录使用支持文件锁的文件系统，以相同账号、相同操作和相同目标路径重试。
取得锁且核对目标标识后，程序会清理上次的专用暂存内容并重新开始。正在使用、标识不符或链接到其他位置的暂存目录会导致操作中止。
最终文件或恢复目录移至目标路径前，程序会先删除多余的明文快照和压缩包。中断后若不重试，残留文件不会自行消失。
旧版无标识的暂存目录不会自动回收。若目标已经存在，请先检查已有结果，程序不会覆盖它。
此命令与后台定时数据库备份分开运行。

MySQL 恢复会将数据库导出到新目录的 `conf/mysql.sql`，原库配置只保留为 `conf/db.properties.source`。
该文件含敏感信息。为避免误写原库，命令不会自动导入或启用原连接。请准备独立空库与仅有目标库权限的账号，
确认归档来源可信后，在隔离环境导入。例如使用保存了目标连接参数的受限选项文件执行以下命令。

```shell
mysql --defaults-file=/private/restore.cnf --default-character-set=utf8mb4 restored_blog < /srv/restored/conf/mysql.sql
```

核对新库的 SQL 版本、表数量、文章、历史、草稿、评论和站点设置后，为副本配置指向新库的
`conf/db.properties`，检查主机、端口、库名、JDBC 地址和账号，确认未引用原库再启动。
把 SQL 文件和原配置移到受保护的离线存储中。

## 跨数据库复制

Java 接口 `SiteDatabaseCopy.copy(source, target)` 支持 MySQL InnoDB 和 SQLite 双向离线迁移。
两条 JDBC 连接需独占，调用时启用自动提交。请先停写并保留完整归档，目标必须是与源库同版本的独立空结构。
SQL 34 复制 21 张标准表，SQL 35 增加发布回执表 log_publication，共 22 张。程序拒绝非空目标、额外的表和无法唯一标识的数据。每张表按标识和字段摘要核对后
再提交目标事务。附件、主题和插件通过整站归档迁移。原站连接配置不适用于新引擎。

## MySQL 恢复演练

`backupSqlFile.restoreDrill` 默认在每周日 03:00 运行。它选择最新备份，必要时在内存中解密，
然后在同一个 MySQL 服务创建 `zrlog_restore_drill_<时间>_<随机值>` 临时数据库。演练只向该
临时库回放 SQL，检查 `log`、`user`、`website` 三张核心表和行数，完成后在 `finally` 中删除
临时库，不会写入生产数据库。

数据库账号需要能够创建和删除匹配前缀的数据库，并在临时库内执行
`CREATE TABLE`、`DROP TABLE`、`ALTER TABLE`、`INSERT` 和 `LOCK TABLES`。建议只授权临时库前缀，
不要为演练单独开放对其他业务库的写权限。示例授权需按实际 MySQL 账号调整：

```sql
GRANT SELECT, INSERT, CREATE, DROP, ALTER, LOCK TABLES
  ON `zrlog\_restore\_drill\_%`.* TO 'zrlog'@'%';
```

正常成功和可捕获失败都会立即删除临时库。如果进程被强制终止，下一次演练会删除超过 24 小时
的同前缀残留库；运维也可以从 `information_schema.schemata` 查询此前缀并确认后手工清理。
恢复成功或失败沿用插件已有的通知渠道设置。

## RPO 与 RTO

- 默认备份周期为 24 小时，在线更新保护把 36 小时内的备份视为近期备份。因此默认目标 RPO
  不超过 24 小时；修改备份 cron 后应同步评估 RPO。
- 恢复演练默认每周一次，在线更新保护要求最近 8 天内存在成功记录，并且已验证文件 SHA-256
  与最近备份一致。条件不满足时必须在后台明确接受风险才可继续在线更新。
- 单次演练超时为 30 分钟。实际 RTO 取决于 SQL 文件大小、MySQL 性能和业务恢复步骤；上线前
  应以生产规模备份测量完整恢复时间，不能把 30 分钟调度超时直接当作承诺的 RTO。

## 验证

普通测试：

```shell
./mvnw -q test
```

真实 MySQL 集成测试：

```shell
ZRLOG_RESTORE_TEST_JDBC_URL=jdbc:mysql://127.0.0.1:3306/zrlog \
ZRLOG_RESTORE_TEST_USER=zrlog \
ZRLOG_RESTORE_TEST_PASSWORD=secret \
./mvnw -q -Dtest=RestoreDrillMysqlIntegrationTest test
```

集成测试会确认核心表可恢复，并验证测试前后没有新增的 `zrlog_restore_drill_%` 数据库。

## 支持的系统

- mac (intel & aarch64)
- linux (amd64 & aarch64)
- windows (intel)

## 构建

```shell
export JAVA_HOME=${HOME}/dev/graalvm-jdk-latest
export PATH=${JAVA_HOME}/bin:$PATH
```

## mysqldump 版本信息

| 库              | 版本                                                     |
|----------------|--------------------------------------------------------|
| x86_64/macosx  | -----                                                  | 
| x86_64/linux   | 8.0.37-0ubuntu0.24.04.1 for Linux on x86_64 ((Ubuntu)) |
| x86_64/macosx  | -----                                                  |
| aarch64/linux  | -----                                                  |
| aarch64/macosx | 8.3.0 for macos14.2 on arm64 (Homebrew)                |

## 原生制品发布

Linux amd64/arm64 制品在上传前会调用 `zrlog-artifact-service`，通过与 `plugin-core`
相同的固定发布版 [`zrlog-build`](https://github.com/zrlog/zrlog-build)
Action（`v1.0.1`，工作流固定完整 SHA）完成压缩和 SHA-256、文件大小校验；客户端用法与故障处理见该仓库 README。
处理成功后才会生成最终制品的 MD5 并上传；处理失败会停止该平台的发布。
服务接收的版本号来自 `zrlog-build` 构建脚本生成的 `plugin.properties`。

发布前需要配置 Actions Secret `ARTIFACT_SERVICE_TOKEN`，可在仓库中单独设置，
或授权该仓库使用同名组织 Secret。在仓库或组织的 Actions Variables 中配置服务地址 `ARTIFACT_SERVICE_URL`。
