# StaffOS DataAgent 开发约定

- 该仓库独立维护商业智能子产品。沿用 StaffOS 产品键 analytics。设计见 [docs/analytics](docs/analytics/README.md)，本地演示的实现范围见 [README](README.md)。
- 后端使用 Java 17 和 Spring Boot 4，JSON 使用 Jackson 3。前端使用 Vue 3、TypeScript 和 ECharts。新增代码注释使用中文。
- 默认以 Docker Compose 分开部署前后端。演示数据限制在本机使用，不发布后端端口。未完成会话、数据权限和清单联调前，不要将演示服务注册到共享平台或接入真实数据。
- 仅 platform-iam 直连底座库。BI 的指标、行列范围和查询在服务端校验，不能从用户请求接收任意 SQL、租户身份或授权范围。
- 更新功能时同步修改文档和用例。验证后端用 `mvn test`，前端用 `npm --prefix web run build`。修改编排后检查 `docker compose config --quiet` 及前后端联调。不得提交凭据或 .env。
