package com.cb.agent.api.http;

import com.cb.agent.AgentPlatformApplication;
import com.cb.agent.app.extract.ExtractionTaskService;
import com.cb.agent.core.llm.LlmClientProvider;
import com.cb.agent.testsupport.ControlledLlm;
import com.cb.agent.testsupport.PersonnelFormRules;
import com.cb.agent.testsupport.RuleLlm;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * HTTP 接口的完整验收：请求经过真实 Tomcat、过滤器、MVC 和应用层，文件存在临时目录。
 *
 * <p>模型使用可暂停的规则假模型，不连接真实模型。固定一个工作线程和两个排队名额，便于稳定地验证异步、
 * 队列满与取消；服务只启动一次，每个用例结束后删除自己的任务，避免依赖测试执行顺序。
 *
 * <p>所有请求都不带 {@code Authorization}：接口不核对调用方的身份。
 */
class HttpApiIntegrationTest {

    private static final String SKILL = "personnel-appointment";
    private static final int MAX_FILE_BYTES = 262_144;
    private static final int MAX_REQUEST_BYTES = 1_048_576;
    private static final Path FORM = Path.of("samples/personnel_form_1.6.json");
    private static final Path XIAOMI = Path.of("samples/personnel_form_xiaomi.json");
    private static final Path TXT = Path.of("samples/personnel_form.txt");
    private static final Path CONTRACT = Path.of("src/test/resources/fixtures/paddle/sample_contract");
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ControlledLlm LLM = new ControlledLlm(new RuleLlm(PersonnelFormRules.rules()));
    private static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(5)).build();

    @TempDir
    static Path store;

    private static ConfigurableApplicationContext context;
    private static ExtractionTaskService tasks;
    private static int port;

    @BeforeAll
    static void start() {
        SpringApplication app = new SpringApplication(AgentPlatformApplication.class, FakeModel.class);
        context = app.run("--server.address=127.0.0.1", "--server.port=0",
                "--agent.store.dir=" + store,
                "--agent.skills.dir=skills", "--agent.tasks.workers=1",
                "--agent.tasks.queue-capacity=2", "--agent.tasks.retention-days=0",
                "--agent.llm.max-concurrency=1", "--agent.api.max-documents=3", "--agent.api.max-files=10",
                "--agent.api.max-file-bytes=" + MAX_FILE_BYTES, "--agent.api.max-request-bytes=" + MAX_REQUEST_BYTES);
        tasks = context.getBean(ExtractionTaskService.class);
        port = Integer.parseInt(context.getEnvironment().getRequiredProperty("local.server.port"));
    }

    @AfterEach
    void clean() {
        LLM.release();
        LLM.failWith(null);
        awaitTrue(() -> tasks.queuedDocuments() == 0 && tasks.runningDocuments() == 0, "所有文档结束");
        for (Map<String, Object> task : tasks.list(null, 200)) {
            tasks.delete((String) task.get("id"));
        }
    }

    @AfterAll
    static void stop() {
        LLM.release();
        if (context != null) {
            context.close();
        }
    }

    @Test
    void 接口不核对身份_带不带Authorization都一样() throws Exception {
        HttpResponse<String> plain = get("/api/v1/skills");
        assertEquals(200, plain.statusCode(), plain.body());
        assertTrue(plain.headers().firstValue("WWW-Authenticate").isEmpty(), "不该向调用方要凭据");
        // 调用方照老习惯带着令牌来也不出错：这个头没有人看
        HttpResponse<String> withHeader = send("GET", "/api/v1/skills", null, null,
                Map.of("Authorization", "Bearer whatever"));
        assertEquals(200, withHeader.statusCode(), withHeader.body());
        assertEquals(plain.body(), withHeader.body());
        // 写错了的请求报的是它自己的错（400），不是"没有权限"
        error(send("POST", "/api/v1/extractions", "application/json", "{".getBytes(StandardCharsets.UTF_8),
                Map.of()), 400, "bad_request");
        assertEquals(200, get("/actuator/health").statusCode());
        assertEquals(200, get("/actuator/metrics").statusCode());
        assertTrue(tasks.list(null, 200).isEmpty());
    }

    @Test
    void 接口一览_地址都是资源的名字_做什么由HTTP方法表示() {
        RequestMappingHandlerMapping mappings =
                context.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
        Set<String> endpoints = new TreeSet<>();
        mappings.getHandlerMethods().forEach((mapping, handler) -> {
            for (String path : mapping.getPatternValues()) {
                if (path.startsWith("/api/")) {
                    mapping.getMethodsCondition().getMethods().forEach(method -> endpoints.add(method + " " + path));
                }
            }
        });
        // 这就是 README 和教程 03 里的那张接口表：加接口、改地址时，这里和那两处一起改。
        // 地址里没有动词：取消是给任务提交一个 cancellation，选 skill 回来的是 routings
        assertEquals(new TreeSet<>(Set.of(
                "POST /api/v1/extractions",
                "GET /api/v1/extractions",
                "GET /api/v1/extractions/{id}",
                "GET /api/v1/extractions/{id}/documents/{index}/result",
                "POST /api/v1/extractions/{id}/cancellation",
                "DELETE /api/v1/extractions/{id}",
                "POST /api/v1/documents",
                "POST /api/v1/chunks",
                "POST /api/v1/routings",
                "GET /api/v1/skills")), endpoints);
    }

    @Test
    void 读进来看一眼_回出标题页数版面块和跨页表格每一行在哪一页() throws Exception {
        long before = LLM.entered();
        // 表单上传一个文件：一份两页的任免表
        HttpResponse<String> response = multipart("/api/v1/documents", Map.of(), List.of(upload(FORM)));
        assertEquals(200, response.statusCode(), response.body());
        Map<String, Object> form = maps(body(response).get("documents")).getFirst();
        assertEquals("personnel_form_1.6", form.get("name"));
        assertEquals("干部任免审批表", form.get("title"));
        assertEquals(2, form.get("page_count"));
        assertEquals("paddle-ocr-vl-json", form.get("reader"));
        assertEquals("personnel_form_1.6.json", form.get("source"), "来源是上传的文件名，不是服务器上的临时目录");
        assertEquals(2, ((List<?>) form.get("warnings")).size(), "读取时做的两处特别处理都记了下来：" + form.get("warnings"));
        assertEquals(List.of(1, 2), maps(form.get("pages")).stream().map(page -> page.get("number")).toList());
        List<Map<String, Object>> blocks = maps(form.get("blocks"));
        assertEquals(List.of("heading", "table", "footnote"), blocks.stream().map(block -> block.get("kind")).toList());
        Map<String, Object> table = blocks.get(1);
        assertEquals(1, table.get("page"));
        assertEquals(2, table.get("page_end"));
        assertEquals(2, maps(table.get("regions")).size(), "跨页的表格每页一个位置");
        // 两页上的两张表拼成了一张，每一行仍然记着自己在第几页
        List<?> rowPages = (List<?>) map(table.get("table")).get("row_pages");
        assertEquals(19, rowPages.size());
        assertEquals(10L, rowPages.stream().filter(page -> page.equals(1)).count());
        assertEquals(9L, rowPages.stream().filter(page -> page.equals(2)).count());

        // JSON 请求，一次两份：三页各一个文件的合同读成一份，文档名可以自己起
        Map<String, Object> named = new LinkedHashMap<>(contract());
        named.put("name", "示例合同");
        HttpResponse<String> two = post("/api/v1/documents", documents(form(null), named));
        assertEquals(200, two.statusCode(), two.body());
        List<Map<String, Object>> docs = maps(body(two).get("documents"));
        assertEquals(List.of("personnel_form_1.6", "示例合同"), docs.stream().map(doc -> doc.get("name")).toList());
        assertEquals(3, docs.get(1).get("page_count"));
        assertEquals("软件开发服务合同", docs.get(1).get("title"));

        // 一组里放了两份文档的文件（相当于一个目录里混着放）：按识别时的原始文件分开，来源各写各的那几个文件
        List<Upload> mixed = new ArrayList<>(List.of(upload(FORM)));
        try (Stream<Path> pages = Files.list(CONTRACT)) {
            for (Path page : pages.sorted().toList()) {
                mixed.add(upload(page));
            }
        }
        List<Map<String, Object>> split = maps(body(multipart("/api/v1/documents", Map.of(), mixed)).get("documents"));
        assertEquals(List.of("personnel_form_1.6", "sample_contract"), split.stream().map(doc -> doc.get("name")).toList());
        assertEquals("personnel_form_1.6.json", split.get(0).get("source"));
        assertEquals("sample_contract_0_res.json, sample_contract_1_res.json, sample_contract_2_res.json",
                split.get(1).get("source"));
        // 这时给这一组起一个文档名是说不通的
        error(multipart("/api/v1/documents", Map.of("name", "张三"), mixed), 400, "bad_request");

        // 和别的接口一样：不认识的键、读不了的文件当场回 400
        Map<String, Object> extra = new LinkedHashMap<>(documents(form(null)));
        extra.put("skill", SKILL);
        error(post("/api/v1/documents", extra), 400, "bad_request");
        error(post("/api/v1/documents", documents(Map.of("files", List.of(Map.of("name", "other.json",
                "json", Map.of("a", 1)))))), 400, "bad_request");
        error(multipart("/api/v1/documents", Map.of(), List.of()), 400, "bad_request");
        assertEquals(before, LLM.entered(), "读取不调用模型");
        assertTrue(tasks.list(null, 200).isEmpty(), "只是看一眼，不建任务，不存文件");
    }

    @Test
    void skill清单_切片和规则路由不调用模型() throws Exception {
        long before = LLM.entered();
        Map<String, Object> skill = maps(body(get("/api/v1/skills")).get("skills")).getFirst();
        assertEquals(SKILL, skill.get("name"));
        assertEquals(1, skill.get("version"));
        assertEquals(true, skill.get("extractable"));
        assertNotNull(skill.get("match"));

        Map<String, Object> request = new LinkedHashMap<>(documents(form(null)));
        request.put("text", true);
        Map<String, Object> chunked = body(post("/api/v1/chunks", request));
        Map<String, Object> document = maps(chunked.get("documents")).getFirst();
        assertEquals(2, document.get("pageCount"));
        assertEquals(1, document.get("chunkCount"));
        assertTrue(((String) maps(document.get("chunks")).getFirst().get("text")).contains("林致远"));

        Map<String, Object> routing = map(maps(body(post("/api/v1/routings", documents(form(null))))
                .get("documents")).getFirst().get("routing"));
        assertEquals(SKILL, routing.get("skill"));
        assertEquals("rule", routing.get("method"));
        assertEquals(0.88, routing.get("score"));
        assertFalse(maps(routing.get("candidates")).isEmpty());
        assertEquals(before, LLM.entered());
        assertTrue(tasks.list(null, 200).isEmpty(), "预览不会建立持久化任务");
    }

    @Test
    void 切片的预算可以在请求里调小_大表按行拆开每段重复表头() throws Exception {
        Map<String, Object> request = new LinkedHashMap<>(documents(form(null)));
        request.put("chunkTokens", 300);
        request.put("contextTokens", 600);
        request.put("text", true);
        Map<String, Object> chunked = body(post("/api/v1/chunks", request));
        assertEquals(300, chunked.get("chunkTokens"));
        assertEquals(600, chunked.get("contextTokens"));
        Map<String, Object> document = maps(chunked.get("documents")).getFirst();
        List<Map<String, Object>> chunks = maps(document.get("chunks"));
        assertEquals(chunks.size(), document.get("chunkCount"));
        assertTrue(chunks.size() > 1, "预算调小之后应该切成多片，现在是 " + chunks.size() + " 片");
        assertEquals("c1", chunks.getFirst().get("id"));
        assertEquals(true, chunks.getFirst().get("hasTable"));
        List<String> texts = chunks.stream().map(chunk -> (String) chunk.get("text")).toList();
        assertTrue(texts.stream().anyMatch(text -> text.contains("（表格分段 1/")), texts.toString());
        // 每一段都带着表头的第一行
        long headerRepeats = texts.stream().filter(text -> text.contains("| 姓名 | 林致远 |")).count();
        assertTrue(headerRepeats >= 2, "表头应该在每一段里都出现，现在出现了 " + headerRepeats + " 次");

        // 表单里也能给，写法是普通的文字项；不写 text 就不带每一片的文字
        Map<String, Object> viaForm = body(multipart("/api/v1/chunks",
                Map.of("chunkTokens", "300", "contextTokens", "600"), List.of(upload(FORM))));
        List<Map<String, Object>> formChunks = maps(maps(viaForm.get("documents")).getFirst().get("chunks"));
        assertEquals(chunks.size(), formChunks.size());
        assertFalse(formChunks.getFirst().containsKey("text"));
        // 写得不对的参数回 400
        request.put("chunkTokens", 0);
        error(post("/api/v1/chunks", request), 400, "bad_request");
        error(multipart("/api/v1/chunks", Map.of("chunkTokens", "很多"), List.of(upload(FORM))), 400, "bad_request");

        // 有章节的文档：每一片有编号、页码，并且带着它所在的章节
        Map<String, Object> sectioned = new LinkedHashMap<>(documents(contract()));
        sectioned.put("chunkTokens", 200);
        sectioned.put("contextTokens", 0);
        List<Map<String, Object>> parts = maps(maps(body(post("/api/v1/chunks", sectioned)).get("documents"))
                .getFirst().get("chunks"));
        assertEquals("c1", parts.getFirst().get("id"));
        assertEquals("1", parts.getFirst().get("pages"));
        assertTrue(parts.stream().anyMatch(part -> ((String) part.get("section")).contains("第三条")),
                "章节名应该出现在切片的概况里：" + parts);
    }

    @Test
    void JSON提交立即返回_轮询后取得带文件溯源的结果() throws Exception {
        LLM.hold();
        long entered = LLM.entered();
        HttpResponse<String> submitted = post("/api/v1/extractions", extraction(SKILL, null, form(null)));
        assertEquals(202, submitted.statusCode());
        String id = (String) body(submitted).get("id");
        assertEquals("/api/v1/extractions/" + id, submitted.headers().firstValue("Location").orElseThrow());
        awaitTrue(() -> LLM.entered() > entered, "文档开始调用模型");
        assertEquals("running", body(get("/api/v1/extractions/" + id)).get("status"));
        error(get(resultPath(id, 0)), 409, "conflict");

        LLM.release();
        Map<String, Object> task = awaitTask(id);
        assertEquals("succeeded", task.get("status"));
        assertEquals(Map.of("llmCalls", 4, "promptTokens", 400, "completionTokens", 40), task.get("usage"));
        HttpResponse<String> response = get(resultPath(id, 0));
        assertEquals(200, response.statusCode());
        assertTrue(response.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
        Map<String, Object> result = body(response);
        assertEquals("林致远", map(result.get("data")).get("姓名"));
        assertEquals(22, map(result.get("summary")).get("ok"));
        Map<String, Object> file = maps(result.get("files")).getFirst();
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(FORM)));
        assertEquals(sha, file.get("sha256"));
        assertEquals("f_" + sha.substring(0, 16), file.get("id"));
        assertEquals(List.of(1, 2), file.get("pages"));
        Map<String, Object> locator = map(map(map(result.get("fields")).get("姓名")).get("locator"));
        assertEquals(file.get("id"), locator.get("file_id"));
        assertEquals("sha256:" + sha, locator.get("file_hash"));
        assertEquals(result, maps(body(get("/api/v1/extractions/" + id + "?results=true"))
                .get("documents")).getFirst().get("result"));
        assertEquals(response.body(), Files.readString(store.resolve(id).resolve("files/result/0.json")));
    }

    @Test
    void 示例任免表抽出来的值和每个值在原件上的位置() throws Exception {
        String id = id(post("/api/v1/extractions", extraction(SKILL, null, form(null))));
        assertEquals("succeeded", awaitTask(id).get("status"));
        Map<String, Object> result = body(get(resultPath(id, 0)));
        assertEquals("personnel_form_1.6", result.get("document"));
        assertEquals("personnel_appointment", result.get("schema"));
        assertEquals(Map.of("name", SKILL, "version", 1), result.get("skill"));

        Map<String, Object> data = map(result.get("data"));
        assertEquals("1975.03（49岁）", data.get("出生年月（岁）"), "年月照原文保留，不推算");
        assertEquals("山东济南", data.get("籍贯"));
        assertEquals("山东青岛", data.get("出生地"), "籍贯和出生地在同一行，不能取反");
        assertEquals("青岚市统计局党组书记、局长", data.get("拟任职务"));
        assertTrue(data.containsKey("拟免职务"));
        assertNull(data.get("拟免职务"), "空着的栏是 null");
        assertEquals("无", data.get("奖惩情况"), "原文明写的“无”保留");
        List<Map<String, Object>> family = maps(data.get("家庭成员及主要社会关系"));
        assertEquals(4, family.size(), "四个人，表头那一行不算");
        assertEquals(Map.of("称谓", "妻子", "姓名", "苏婉清", "年龄", "47", "政治面貌", "中共党员",
                "工作单位及职务", "青岚市第二中学教师"), family.getFirst());

        Map<String, Object> summary = map(result.get("summary"));
        assertEquals(22, summary.get("ok"));
        assertEquals(0, summary.get("unverified"));
        assertEquals(4, summary.get("missing"));
        assertEquals(List.of(), summary.get("needs_review"), "必填的只有姓名，它找到了");

        // 这张表从第 1 页跨到第 2 页：姓名在第 1 页，呈报单位在第 2 页
        Map<String, Object> fields = map(result.get("fields"));
        assertEquals("1", map(fields.get("姓名")).get("pages"));
        assertEquals("2", map(fields.get("呈报单位")).get("pages"));
        Map<String, Object> locator = map(map(fields.get("呈报单位")).get("locator"));
        assertEquals("OCR", locator.get("origin"));
        assertEquals(2, maps(locator.get("evidence_regions")).getFirst().get("page"));
        assertEquals("BLOCK", maps(locator.get("evidence_regions")).getFirst().get("granularity"));
        // 家庭成员的每一项各有自己的出处
        Map<String, Object> member = maps(map(fields.get("家庭成员及主要社会关系")).get("items")).getFirst();
        assertEquals("| 家庭主要成员及重要社会关系 | 妻子 | 苏婉清 | 47 | 中共党员 | 青岚市第二中学教师 |",
                member.get("evidence"));
        assertEquals("2", member.get("pages"));
    }

    @Test
    void 指定的skill不合适时流程照样走完_必填字段进复核清单() throws Exception {
        // 拿任免表的 skill 去抽合同：不报错，状态也是 succeeded，但一个字段都找不到。教程 02 第 7 步贴的就是这个结果
        String id = id(post("/api/v1/extractions", extraction(SKILL, null, form(null), contract())));
        Map<String, Object> task = awaitTask(id);
        assertEquals("succeeded", task.get("status"), "succeeded 说的是流程走完了，不是抽对了");
        List<Map<String, Object>> docs = maps(task.get("documents"));
        assertEquals(List.of("personnel_form_1.6", "sample_contract"), docs.stream().map(doc -> doc.get("name")).toList());
        assertEquals(22, map(docs.get(0).get("summary")).get("ok"), "另一份不受影响");
        Map<String, Object> wrong = map(docs.get(1).get("summary"));
        assertEquals(0, wrong.get("ok"));
        assertEquals(0, wrong.get("unverified"));
        assertEquals(26, wrong.get("missing"));
        assertEquals(List.of("姓名"), wrong.get("needs_review"));
    }

    @Test
    void 识别JSON可以直接嵌进请求里_也能指定文档名() throws Exception {
        Map<String, Object> group = Map.of("name", "接口样例", "files", List.of(Map.of("name", "form.json",
                "json", JSON.readValue(Files.readAllBytes(FORM), Object.class))));
        HttpResponse<String> submitted = post("/api/v1/extractions", extraction(SKILL, null, group));
        assertEquals(202, submitted.statusCode());
        String id = (String) body(submitted).get("id");
        assertEquals("succeeded", awaitTask(id).get("status"));
        assertEquals("接口样例", body(get(resultPath(id, 0))).get("document"));
    }

    @Test
    void XiaomiOCR和txt也能提交_出处分别到页和到行() throws Exception {
        Map<String, Object> xiaomi = Map.of("name", "小米样例", "format", "xiaomi-ocr-json", "files",
                List.of(Map.of("name", "x.json", "json", JSON.readValue(Files.readAllBytes(XIAOMI), Object.class))));
        Map<String, Object> txt = Map.of("files", List.of(Map.of("name", "form.txt", "text", Files.readString(TXT))));
        HttpResponse<String> submitted = post("/api/v1/extractions", extraction(SKILL, null, xiaomi, txt));
        assertEquals(202, submitted.statusCode(), submitted.body());
        String id = id(submitted);
        assertEquals("succeeded", awaitTask(id).get("status"));

        // Xiaomi-OCR：和 PaddleOCR-VL 的那份示例抽出来一样多；出处有文件、有页，没有框
        Map<String, Object> first = body(get(resultPath(id, 0)));
        assertEquals("小米样例", first.get("document"));
        assertEquals(22, map(first.get("summary")).get("ok"));
        Map<String, Object> firstFile = maps(first.get("files")).getFirst();
        assertEquals(List.of(1, 2), firstFile.get("pages"));
        Map<String, Object> ocr = map(map(map(first.get("fields")).get("姓名")).get("locator"));
        assertEquals(firstFile.get("id"), ocr.get("file_id"));
        assertEquals("OCR", ocr.get("origin"));
        assertEquals("PAGE", maps(ocr.get("evidence_regions")).getFirst().get("granularity"));
        assertEquals(1, maps(ocr.get("evidence_regions")).getFirst().get("page"));

        // txt：没有页，出处是行号；文件那一层照样有
        Map<String, Object> second = body(get(resultPath(id, 1)));
        assertEquals("form", second.get("document"));
        assertEquals("林致远", map(second.get("data")).get("姓名"));
        Map<String, Object> secondFile = maps(second.get("files")).getFirst();
        assertEquals("form.txt", secondFile.get("name"));
        assertEquals(List.of(), secondFile.get("pages"));
        Map<String, Object> name = map(map(second.get("fields")).get("姓名"));
        assertEquals("3", name.get("lines"));
        assertFalse(name.containsKey("pages"));
        Map<String, Object> plain = map(name.get("locator"));
        assertEquals(secondFile.get("id"), plain.get("file_id"));
        assertEquals("NATIVE", plain.get("origin"));
        assertEquals(3, maps(plain.get("evidence_regions")).getFirst().get("line"));
    }

    @Test
    void txt可以用multipart上传_切片预览里没有页数() throws Exception {
        HttpResponse<String> response = multipart("/api/v1/chunks", Map.of(), List.of(upload(TXT)));
        assertEquals(200, response.statusCode(), response.body());
        Map<String, Object> document = maps(body(response).get("documents")).getFirst();
        assertEquals("personnel_form", document.get("name"));
        assertNull(document.get("pageCount"));
        assertEquals(1, document.get("chunkCount"));

        Map<String, Object> routing = map(maps(body(multipart("/api/v1/routings", Map.of(), List.of(upload(XIAOMI))))
                .get("documents")).getFirst().get("routing"));
        assertEquals(SKILL, routing.get("skill"), "Xiaomi-OCR 读出来的标题一样能用来选 skill");
    }

    @Test
    void 指定的格式和内容对不上_或者扩展名不认识时回400() throws Exception {
        Map<String, Object> wrong = new LinkedHashMap<>(form(null));
        wrong.put("format", "xiaomi-ocr-json");
        HttpResponse<String> response = post("/api/v1/extractions", extraction(SKILL, null, wrong));
        error(response, 400, "bad_request");
        assertTrue(response.body().contains("paddle-ocr-vl-json"), response.body());
        error(post("/api/v1/routings", documents(wrong)), 400, "bad_request");

        Map<String, Object> pdf = Map.of("files", List.of(Map.of("name", "scan.pdf", "content", "JVBERg==")));
        HttpResponse<String> unsupported = post("/api/v1/extractions", extraction(SKILL, null, pdf));
        error(unsupported, 400, "bad_request");
        assertTrue(unsupported.body().contains(".txt"), unsupported.body());
        assertTrue(tasks.list(null, 200).isEmpty());
    }

    @Test
    void multipart多文件按文档分组_auto部分成功且未路由文档没有模型调用() throws Exception {
        List<Upload> files = new ArrayList<>();
        files.add(upload(FORM));
        try (Stream<Path> pages = Files.list(CONTRACT)) {
            for (Path page : pages.sorted().toList()) {
                files.add(upload(page));
            }
        }
        HttpResponse<String> submitted = multipart("/api/v1/extractions", Map.of("skill", "auto"), files);
        assertEquals(202, submitted.statusCode());
        String id = (String) body(submitted).get("id");
        Map<String, Object> task = awaitTask(id);
        assertEquals("partial", task.get("status"));
        List<Map<String, Object>> docs = maps(task.get("documents"));
        assertEquals(2, docs.size());
        Map<String, Object> succeeded = docs.stream().filter(d -> d.get("status").equals("succeeded"))
                .findFirst().orElseThrow();
        Map<String, Object> unrouted = docs.stream().filter(d -> d.get("status").equals("unrouted"))
                .findFirst().orElseThrow();
        assertEquals("rule", map(succeeded.get("routing")).get("method"));
        assertEquals(1, maps(succeeded.get("files")).size());
        assertEquals("none", map(unrouted.get("routing")).get("method"));
        assertEquals(3, maps(unrouted.get("files")).size());
        assertEquals(0, map(unrouted.get("usage")).get("llmCalls"));
        error(get(resultPath(id, (Integer) unrouted.get("index"))), 409, "conflict");
        assertEquals(200, get(resultPath(id, (Integer) succeeded.get("index"))).statusCode());
    }

    @Test
    void auto不能确定时返回unrouted与候选() throws Exception {
        long before = LLM.entered();
        Map<String, Object> group = contract();
        HttpResponse<String> preview = post("/api/v1/routings", documents(group));
        assertEquals("none", map(maps(body(preview).get("documents")).getFirst().get("routing")).get("method"));
        HttpResponse<String> submitted = post("/api/v1/extractions", extraction("auto", null, group));
        assertEquals(202, submitted.statusCode());
        String id = (String) body(submitted).get("id");
        Map<String, Object> task = awaitTask(id);
        assertEquals("unrouted", task.get("status"));
        assertFalse(maps(map(maps(task.get("documents")).getFirst().get("routing")).get("candidates")).isEmpty());
        assertEquals(before, LLM.entered());
    }

    @Test
    void 幂等键支持请求头_重放回200_内容冲突回409() throws Exception {
        String key = "http-" + UUID.randomUUID();
        Map<String, Object> request = extraction(SKILL, null, form(null));
        HttpResponse<String> first = post("/api/v1/extractions", request, Map.of("Idempotency-Key", key));
        assertEquals(202, first.statusCode());
        String id = (String) body(first).get("id");
        HttpResponse<String> again = post("/api/v1/extractions", request, Map.of("Idempotency-Key", key));
        assertEquals(200, again.statusCode());
        assertEquals(id, body(again).get("id"));
        assertEquals(key, body(again).get("idempotencyKey"));
        error(post("/api/v1/extractions", extraction(SKILL, null, form("不同的文档名")),
                Map.of("Idempotency-Key", key)), 409, "conflict");
        error(post("/api/v1/extractions", extraction(SKILL, "body-key", form(null)),
                Map.of("Idempotency-Key", "header-key")), 400, "bad_request");
        assertEquals(4, map(awaitTask(id).get("usage")).get("llmCalls"));
        assertEquals(1, maps(body(get("/api/v1/extractions?status=succeeded&limit=1")).get("tasks")).size());
    }

    @Test
    void 队列满回503及RetryAfter_取消排队任务释放名额() throws Exception {
        LLM.hold();
        long entered = LLM.entered();
        String running = id(post("/api/v1/extractions", extraction(SKILL, null, form(null))));
        awaitTrue(() -> LLM.entered() > entered, "第一份开始处理");
        String waiting = id(post("/api/v1/extractions", extraction(SKILL, null, form("甲"), form("乙"))));
        assertEquals("queued", body(get("/api/v1/extractions/" + waiting)).get("status"));
        assertEquals(2.0, metric("agent.extraction.queued", ""));
        assertEquals(1.0, metric("agent.extraction.running", ""));
        assertEquals(1.0, metric("agent.llm.inflight", ""));
        HttpResponse<String> rejected = post("/api/v1/extractions", extraction(SKILL, null, form(null)));
        error(rejected, 503, "queue_full");
        assertEquals("30", rejected.headers().firstValue("Retry-After").orElseThrow());
        assertEquals(2, maps(body(get("/api/v1/extractions")).get("tasks")).size());

        assertEquals("canceled", body(postEmpty("/api/v1/extractions/" + waiting + "/cancellation")).get("status"));
        assertEquals(0.0, metric("agent.extraction.queued", ""));
        String next = id(post("/api/v1/extractions", extraction(SKILL, null, form("下一份"))));
        assertEquals("queued", body(get("/api/v1/extractions/" + next)).get("status"));
        postEmpty("/api/v1/extractions/" + running + "/cancellation");
        assertEquals("canceled", awaitTask(running).get("status"));
        LLM.release();
        assertEquals("succeeded", awaitTask(next).get("status"));
    }

    @Test
    void 取消中断正在处理的文档_结束前不能删除_删除后查不到() throws Exception {
        LLM.hold();
        long entered = LLM.entered();
        String id = id(post("/api/v1/extractions", extraction(SKILL, null, form("甲"), form("乙"))));
        awaitTrue(() -> LLM.entered() > entered, "第一份开始处理");
        error(send("DELETE", "/api/v1/extractions/" + id, null, null, Map.of()), 409, "conflict");
        Map<String, Object> canceling = body(postEmpty("/api/v1/extractions/" + id + "/cancellation"));
        assertEquals(true, canceling.get("cancelRequested"));
        assertEquals("canceled", maps(canceling.get("documents")).get(1).get("status"));
        assertEquals("canceled", awaitTask(id).get("status"));
        error(get(resultPath(id, 0)), 409, "conflict");
        assertEquals(204, send("DELETE", "/api/v1/extractions/" + id, null, null, Map.of()).statusCode());
        assertFalse(Files.exists(store.resolve(id)));
        error(get("/api/v1/extractions/" + id), 404, "not_found");
        error(get(resultPath(id, 0)), 404, "not_found");
        error(send("DELETE", "/api/v1/extractions/" + id, null, null, Map.of()), 404, "not_found");
    }

    @Test
    void 请求错误使用统一JSON结构与明确状态码() throws Exception {
        error(send("POST", "/api/v1/extractions", "application/json", "{".getBytes(StandardCharsets.UTF_8),
                Map.of()), 400, "bad_request");
        error(post("/api/v1/extractions", List.of()), 400, "bad_request");
        error(post("/api/v1/extractions", Map.of("skill", SKILL)), 400, "bad_request");
        Map<String, Object> forbidden = new LinkedHashMap<>(extraction(SKILL, null, form(null)));
        forbidden.put("baseUrl", "http://example.com");
        error(post("/api/v1/extractions", forbidden), 400, "bad_request");
        Map<String, Object> options = new LinkedHashMap<>(extraction(SKILL, null, form(null)));
        options.put("options", Map.of("topK", 0));
        error(post("/api/v1/extractions", options), 400, "bad_request");
        HttpResponse<String> unknownSkill = post("/api/v1/extractions", extraction("no-such-skill", null, form(null)));
        error(unknownSkill, 400, "bad_request");
        assertTrue(unknownSkill.body().contains("没有名为 no-such-skill 的 skill。现有的：" + SKILL),
                "要告诉调用方有哪些可以选：" + unknownSkill.body());
        error(get("/api/v1/no-such-endpoint"), 404, "not_found");
        error(send("PUT", "/api/v1/skills", null, null, Map.of()), 405, "method_not_allowed");
        error(send("POST", "/api/v1/extractions", "text/plain", "text".getBytes(StandardCharsets.UTF_8),
                Map.of()), 415, "unsupported_media_type");
        error(get("/api/v1/extractions?limit=0"), 400, "bad_request");
        error(get("/api/v1/extractions?limit=bad"), 400, "bad_request");
        error(get("/api/v1/extractions?status=done"), 400, "bad_request");
        assertTrue(tasks.list(null, 200).isEmpty());
    }

    @Test
    void 上传文件与总大小超限回413_文件个数超限回400() throws Exception {
        error(multipart("/api/v1/extractions", Map.of("skill", SKILL),
                List.of(new Upload("large.json", new byte[MAX_FILE_BYTES + 1]))), 413, "too_large");
        List<Upload> total = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            total.add(new Upload("part" + i + ".json", new byte[MAX_FILE_BYTES]));
        }
        error(multipart("/api/v1/extractions", Map.of("skill", SKILL), total), 413, "too_large");
        List<Upload> many = new ArrayList<>();
        for (int i = 0; i < 11; i++) {
            many.add(new Upload("part" + i + ".json", Files.readAllBytes(FORM)));
        }
        error(multipart("/api/v1/extractions", Map.of("skill", SKILL), many), 400, "bad_request");
        assertTrue(tasks.list(null, 200).isEmpty());
    }

    @Test
    void 分块请求回411_已知超大请求在读取正文前回413() throws Exception {
        HttpRequest chunked = HttpRequest.newBuilder(uri("/api/v1/extractions")).timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new java.io.ByteArrayInputStream(
                        "{}".getBytes(StandardCharsets.UTF_8)))).build();
        error(HTTP.send(chunked, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)), 411, "length_required");

        // 只发送头就能拿到拒绝，证明过滤器在把正文读进内存前检查了 Content-Length。
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            String headers = "POST /api/v1/extractions HTTP/1.1\r\nHost: 127.0.0.1:" + port
                    + "\r\nContent-Type: application/json"
                    + "\r\nContent-Length: 3145728\r\nConnection: close\r\n\r\n";
            socket.getOutputStream().write(headers.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            socket.shutdownOutput();
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(response.startsWith("HTTP/1.1 413"), response);
            assertTrue(response.contains("too_large"), response);
        }
        assertTrue(tasks.list(null, 200).isEmpty());
    }

    @Test
    void 健康检查含队列和磁盘信息_指标记录文档调用与token() throws Exception {
        double documentsBefore = metricOrZero("agent.extraction.documents", "?tag=skill:" + SKILL + "&tag=status:succeeded");
        double callsBefore = metricOrZero("agent.extraction.llm.calls", "?tag=skill:" + SKILL);
        double promptBefore = metricOrZero("agent.extraction.llm.tokens", "?tag=skill:" + SKILL + "&tag=type:prompt");
        double completionBefore = metricOrZero("agent.extraction.llm.tokens", "?tag=skill:" + SKILL + "&tag=type:completion");
        String id = id(post("/api/v1/extractions", extraction(SKILL, null, form(null))));
        assertEquals("succeeded", awaitTask(id).get("status"));
        // 状态先落库、随后记录指标，因此明确等计量完成，避免两个线程恰好交错导致偶发失败。
        awaitTrue(() -> {
            try {
                return metric("agent.extraction.llm.calls", "?tag=skill:" + SKILL) == callsBefore + 4;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }, "模型用量已计入指标");
        assertEquals(documentsBefore + 1, metric("agent.extraction.documents", "?tag=skill:" + SKILL + "&tag=status:succeeded"));
        assertEquals(promptBefore + 400, metric("agent.extraction.llm.tokens", "?tag=skill:" + SKILL + "&tag=type:prompt"));
        assertEquals(completionBefore + 40, metric("agent.extraction.llm.tokens", "?tag=skill:" + SKILL + "&tag=type:completion"));
        Map<String, Object> health = body(get("/actuator/health"));
        assertEquals("UP", health.get("status"));
        Map<String, Object> detail = map(map(map(health.get("components")).get("tasks")).get("details"));
        assertEquals(0, detail.get("queued"));
        assertEquals(0, detail.get("running"));
        assertEquals(1, detail.get("llmLimit"));
        assertEquals(true, detail.get("storeUsable"));
        assertTrue(((Number) detail.get("storeFreeBytes")).longValue() > 0);
        assertEquals(0.0, metric("agent.llm.inflight", ""));
        assertEquals(0.0, metric("agent.llm.waiting", ""));
        assertTrue(maps(body(get("/actuator/metrics/agent.extraction.duration?tag=skill:" + SKILL
                + "&tag=status:succeeded")).get("measurements")).size() >= 2);
    }

    /** 假模型的装配只在此测试主动加入，不会被其他应用装配测试扫描到。 */
    @TestConfiguration(proxyBeanMethods = false)
    static class FakeModel {

        @Bean
        @Primary
        LlmClientProvider integrationLlmClientProvider() {
            return (model, baseUrl) -> LLM;
        }
    }

    /** 一个要上传的文件，名字始终只包含文件名。 */
    private record Upload(String name, byte[] bytes) {
    }

    private static Upload upload(Path file) throws IOException {
        return new Upload(file.getFileName().toString(), Files.readAllBytes(file));
    }

    private static Map<String, Object> form(String name) throws IOException {
        Map<String, Object> group = new LinkedHashMap<>();
        if (name != null) {
            group.put("name", name);
        }
        group.put("files", List.of(file(FORM)));
        return group;
    }

    private static Map<String, Object> contract() throws IOException {
        List<Map<String, Object>> files = new ArrayList<>();
        try (Stream<Path> pages = Files.list(CONTRACT)) {
            for (Path page : pages.sorted().toList()) {
                files.add(file(page));
            }
        }
        return Map.of("files", files);
    }

    private static Map<String, Object> file(Path file) throws IOException {
        return Map.of("name", file.getFileName().toString(), "content", Base64.getEncoder().encodeToString(Files.readAllBytes(file)));
    }

    @SafeVarargs
    private static Map<String, Object> documents(Map<String, Object>... groups) {
        return Map.of("documents", List.of(groups));
    }

    @SafeVarargs
    private static Map<String, Object> extraction(String skill, String key, Map<String, Object>... groups) {
        Map<String, Object> request = new LinkedHashMap<>(documents(groups));
        request.put("skill", skill);
        if (key != null) {
            request.put("idempotencyKey", key);
        }
        return request;
    }

    private static URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    private static HttpResponse<String> get(String path) throws Exception {
        return send("GET", path, null, null, Map.of());
    }

    private static HttpResponse<String> postEmpty(String path) throws Exception {
        return send("POST", path, null, null, Map.of());
    }

    private static HttpResponse<String> post(String path, Object body) throws Exception {
        return post(path, body, Map.of());
    }

    private static HttpResponse<String> post(String path, Object body, Map<String, String> headers) throws Exception {
        return send("POST", path, "application/json", JSON.writeValueAsBytes(body), headers);
    }

    private static HttpResponse<String> send(String method, String path, String contentType, byte[] body,
                                              Map<String, String> headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(uri(path)).timeout(Duration.ofSeconds(10));
        if (contentType != null) {
            request.header("Content-Type", contentType);
        }
        headers.forEach(request::header);
        request.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    /** 使用真实 multipart 字节，不借助 MVC 的模拟请求，以覆盖容器的表单解析。 */
    private static HttpResponse<String> multipart(String path, Map<String, String> fields, List<Upload> files) throws Exception {
        String boundary = "agent-integration-" + UUID.randomUUID();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        for (Map.Entry<String, String> field : fields.entrySet()) {
            body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + field.getKey()
                    + "\"\r\n\r\n" + field.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        for (Upload file : files) {
            body.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"files\"; filename=\""
                    + file.name() + "\"\r\nContent-Type: application/json\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            body.write(file.bytes());
            body.write("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        body.write(("--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII));
        return send("POST", path, "multipart/form-data; boundary=" + boundary, body.toByteArray(), Map.of());
    }

    private static String id(HttpResponse<String> submitted) {
        assertEquals(202, submitted.statusCode(), submitted.body());
        return (String) body(submitted).get("id");
    }

    private static String resultPath(String id, int index) {
        return "/api/v1/extractions/" + id + "/documents/" + index + "/result";
    }

    private static Map<String, Object> awaitTask(String id) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < deadline) {
            HttpResponse<String> response = get("/api/v1/extractions/" + id);
            assertEquals(200, response.statusCode(), response.body());
            Map<String, Object> task = body(response);
            if (!List.of("queued", "running").contains(task.get("status"))) {
                return task;
            }
            Thread.sleep(20);
        }
        fail("等了 20 秒任务还没结束：" + id);
        return Map.of();
    }

    private static void awaitTrue(BooleanSupplier condition, String what) {
        long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                fail("等了 20 秒还没等到：" + what);
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                fail("等待时被中断", e);
            }
        }
    }

    private static double metric(String name, String query) throws Exception {
        HttpResponse<String> response = get("/actuator/metrics/" + name + query);
        assertEquals(200, response.statusCode(), response.body());
        return ((Number) maps(body(response).get("measurements")).getFirst().get("value")).doubleValue();
    }

    private static double metricOrZero(String name, String query) throws Exception {
        HttpResponse<String> response = get("/actuator/metrics/" + name + query);
        if (response.statusCode() == 404) {
            return 0;
        }
        assertEquals(200, response.statusCode(), response.body());
        return ((Number) maps(body(response).get("measurements")).getFirst().get("value")).doubleValue();
    }

    private static void error(HttpResponse<String> response, int status, String code) {
        assertEquals(status, response.statusCode(), response.body());
        Map<String, Object> outer = body(response);
        assertEquals(List.of("error"), new ArrayList<>(outer.keySet()));
        Map<String, Object> error = map(outer.get("error"));
        assertEquals(code, error.get("code"));
        assertTrue(error.get("message") instanceof String message && !message.isBlank(), response.body());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> body(HttpResponse<String> response) {
        return JSON.readValue(response.body(), Map.class);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> maps(Object value) {
        return (List<Map<String, Object>>) value;
    }
}
