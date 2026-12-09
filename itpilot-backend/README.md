# ITPilot后端

## 从入口跟一次请求

`src/main/java/com/itpilot/ItPilotApplication.java`中的`main`是Java进程入口。`SpringApplication.run`启动Spring Boot并创建应用容器。容器按包扫描发现Controller、Service和配置类，调用它们的构造器提供依赖，最后启动Tomcat监听HTTP请求。

`pom.xml`是Maven读取的构建说明。Spring Boot父POM提供一组相互配合的依赖和插件版本。后端声明Web MVC、参数校验、MyBatis-Plus、PostgreSQL驱动、Redis客户端与测试库。Maven Wrapper让不同电脑使用同一Maven版本。

以创建工单为例，从前端表单点“创建工单”会发出`POST /api/tickets`。Vite把请求转发给Java后端。后端代码经过下列步骤。

| 类或方法 | 处理过程 |
| --- | --- |
| `TicketController.create` | 接收JSON。Spring把参数组装成`TicketRequests.Create`，并使用`@Valid`校验标题、描述和优先级。 |
| `TicketService.create` | 使用演示用户创建待处理工单，填写时间。调用Mapper写入工单，再写第一条记录。两步由一个事务提交。 |
| `TicketMapper`和`TicketRecordMapper` | MyBatis-Plus生成基础SQL，执行插入、查询和更新。改变状态前，`lockById`锁住当前工单行，后到的事务等前一个完成再读取状态。 |
| `Ticket`和`TicketRecord` | 对应`it_ticket`和`ticket_record`。其中的ID和时间字段会随查询结果返回。 |
| `TicketService.list`和`get` | `list`按创建时间和ID倒序加载列表。`get`在同一只读事务快照中加载工单和时间线。 |
| `TicketService.updateStatus` | 检查当前状态允许的目标状态，一次事务同时更新工单并增加记录。重复提交相同状态会直接返回当前工单。 |
| `ApiResponse`和`ApiExceptionHandler` | 为工单返回统一的成功标记、信息、数据。常见校验、数据库和业务错误映射成对应的HTTP状态及同一响应格式。 |
| `MyBatisConfig` | 配置MyBatis Mapper接口所在的包，Spring将生成的Mapper对象交给Service使用。 |
| `HealthController.health` | 保留`/api/health`，访问成功代表HTTP服务有响应。 |
| `ReadinessController.readiness` | 向PostgreSQL发送查询、检查pgvector扩展，并向Redis发送PING。三项都成功才返回HTTP 200。 |

`application.yml`读取根目录`.env`或进程环境。HikariCP管理JDBC连接池，Mapper通过连接池访问PostgreSQL。Redis是独立的内存数据服务，Redis客户端通过TCP发送PING并收到PONG，之后可用同一连接配置支持缓存或会话。

工单状态使用`PENDING`（待处理）、`IN_PROGRESS`（处理中）、`RESOLVED`（已解决）和`CLOSED`（已关闭）。演示账号来自初始化SQL，登录权限和工单确认机制是后续模块。

| 方法 | 路径 | 成功状态 |
| --- | --- | --- |
| GET | `/api/health` | 200 |
| GET | `/api/health/readiness` | 200 |
| POST | `/api/tickets` | 201 |
| GET | `/api/tickets` | 200 |
| GET | `/api/tickets/{id}` | 200 |
| PATCH | `/api/tickets/{id}/status` | 200 |

运行方式和数据库参数见[项目README](../README.md)。
