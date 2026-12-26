# Design & Implementation Plan: Custom Engine Configuration & Engine Subdomain Selection for Notebook

> **Obsolete — do not implement.** Notebook and its engine APIs were removed from the Kyuubi server in this fork. Kept as design history only.

This document collects all the architecture analysis, the code flow of each function, the Zookeeper Discovery mechanism, multi-user isolation, the UX design that separates Engine Management, the handling of the Optimistic Locking error, the list of real source files to change, and the split into small tasks to implement the feature **Custom Engine Configuration & Engine Subdomain Selection for each Notebook** on the Kyuubi system.

---

## 1. Context & Objectives

### Current context:
Today, when a user logs in and creates/opens a Notebook, Kyuubi Server automatically assigns that user's session to a default Spark Driver Pod (`default`). The user cannot yet:
- Customize RAM, CPU or Spark Configs for their own Engine.
- Start several Engines in parallel for different kinds of work (for example: a light Notebook for fast ETL, a heavy Notebook for Data Science/ML).
- Freely choose which Engine serves which Notebook.

### Implementation goals:
1. **Multi-Engine per User (Multi-Engine Subdomain):** Let one user create and own several independent Engine Pods on Kubernetes in parallel, each with its own name (`subdomain`) and its own configuration.
2. **Separation of UX Concerns:**
   - **Engine management outside, on its own:** Provide an Engine Preset management UI (`EngineConfigDialog.vue`) where the user defines and saves independent Engine configurations.
   - **Choose & switch Engine freely inside the Notebook:** Let the user assign or switch the Engine template (`runtimeProfile`) directly on the Header Bar while editing a Notebook.
3. **Strict Input Control & Optimistic Locking handling:** Apply strict Form Validation (K8s DNS label pattern, Memory unit `2g`/`512m`, Cores range) and fully handle the Optimistic Locking error when switching Engine.
4. **Shared Libraries & `%pip list` support (`sys.path` & `magic_pip` patch):** Make sure Notebooks that run on the same Engine Pod automatically see libraries installed with `%pip install`, and let users check the library list with the `%pip list` command.

---

## 2. Survey of the Kyuubi Core Architecture & the Zookeeper Discovery Mechanism

### 2.1. Feasibility: **100% FEASIBLE (High Feasibility)**

**Apache Kyuubi Core (Backend)** already has a built-in feature called **`Subdomain Engine`**. 

The core config variable in `KyuubiConf.scala`:
👉 **`kyuubi.engine.share.level.subdomain`**

### 2.2. Zookeeper Discovery Mechanism & Naming Standard Path
Kyuubi Server tracks where running Engine Pods are on the cluster using a standard tree-style Zookeeper path:
```text
/kyuubi_1.10.3_USER_SPARK_SQL / <username> / <subdomain>
```

- **Example for the `anonymous` account:**
  - Default engine: `/kyuubi_1.10.3_USER_SPARK_SQL/anonymous/default`
  - The 8GB RAM engine you just named `my-spark-8g`:  
    `/kyuubi_1.10.3_USER_SPARK_SQL/anonymous/my-spark-8g`

### 2.3. Answer on Multi-User Isolation

- **Case 1: SAME User + SAME Subdomain (Shared Engine):**  
  Notebook A and Notebook B of the same user `Alice` both choose `my-spark-8g` -> Both share 1 Engine Pod `my-spark-8g`. This saves K8s RAM/CPU and automatically shares `%pip install` libraries.
- **Case 2: DIFFERENT User + SAME Subdomain (100% Isolated):**  
  User `Alice` chooses `my-spark-8g` and User `Bob` also chooses `my-spark-8g`. Because Kyuubi splits the Zookeeper Path by `<username>` (`/alice/my-spark-8g` vs `/bob/my-spark-8g`), the system creates **2 fully separate K8s Pods**, with security and RAM/CPU memory 100% isolated!

---

## 3. Streamlined User Flow & Optimistic Locking Fix

### 3.1. Decoupled UX Flow Design:
1. **Engine Profile management outside:** The user has an **⚙️ Engine Settings** button in the Sidebar / Header to open `EngineConfigDialog.vue` to create or edit Engine templates (`default`, `engine-small`, `engine-heavy`).
2. **Streamlined Create Notebook form (`NotebookSidebar.vue`):** Only Name, Language and a Dropdown to choose an existing Engine template.
3. **Switch Engine freely on the Header Bar (`index.vue`):** Every open Notebook has an `el-select` Dropdown to choose the Engine. When the user switches to another Engine -> Call the API to update `runtimeProfile` and restart the Session with the new Engine.

### 3.2. Handling the Optimistic Locking Error when switching Engine (`the object was modified since it was read`):
- **Error context:** When cells are auto-saved, `notebook.version` in the DB goes up. Sending the old `version` from the Frontend triggers the `versionConflict` exception.
- **Solution:**
  1. In `onEngineProfileChange` (`index.vue`), remove the required `version` parameter from the PATCH payload so the Backend uses `expectedVersionOf(null, current)` from the DB.
  2. Set `notebook.value = updated` right after calling `updateNotebook` to resync the model and the latest `version` in the Vue reactive state.

### 3.3. Architecture Improvement: Lazy Session & On-demand Compute Binding:
- **Context & Problem:** When a Notebook is first created, the system silently creates a `NotebookSession` connected to `default`. When the user switches to another Engine (`light-engine`/`heavy-engine`), the old `default` session running in the background can easily get stuck in the `lazy val engine` cache in Kyuubi Core.
- **Optimal Solution (Agreed):**
  1. **Lightweight Notebook creation:** Remove Engine selection from the Create Notebook dialog. Do not create a background Compute Session when a document is just created.
  2. **Open the Notebook & choose the Engine on the Header:** When the user opens a Notebook they see the Engine Picker on the Header Bar. No Compute Session is started on the Cluster until something is executed.
  3. **On-demand Compute start on the first Run:** When the user clicks **Run cell**, the system then creates the first `NotebookSession` with the Subdomain of the chosen Engine. This makes sure 100% that no extra `default` Pod is ever created and no old session cache gets stuck!

### 3.4. Compatibility with Both Subdomain Keys (`subdomain` & `sub.domain`) & LocalStorage:
- **Context & Problem:** Across Kyuubi versions (from 1.2.0 to 1.4.0+), the Subdomain key was renamed from `kyuubi.engine.share.level.sub.domain` to `kyuubi.engine.share.level.subdomain`. Some Kyuubi Core classes still look up the old key, which makes them fall back to `default`.
- **Solution:** Update `PySparkRuntimeAdapter.scala`, `KyuubiSqlRuntimeAdapter.scala` and `NotebookSessionService.scala` to pass both keys at the same time:
  - `kyuubi.engine.share.level.subdomain` -> `subdomain`
  - `kyuubi.engine.share.level.sub.domain` -> `subdomain`
- **Remember Presets in the Frontend:** Use `localStorage` (`'kyuubi_notebook_engine_profiles'`) to store user-created Engine templates so they are restored to the Dropdown after each F5/page reload.

---

## 4. Detailed Flow of Each Code Function (Code Call Graph)

```text
[Web UI] (Click Run Cell)
   │
   ▼ POST /api/v1/notebooks/executions/submit
[NotebookExecutionsResource.scala] -> submit()
   │
   ▼
[NotebookExecutionService.scala] -> submit() -> startExecution()
   │
   ▼
[NotebookSessionService.scala] -> ensureFor()  <-- (Extract runtimeProfile & insert Subdomain overlay)
   │
   ▼
[PySparkRuntimeAdapter.scala] -> startRuntime() <-- (Pack kyuubi.engine.share.level.subdomain)
   │
   ▼
[BackendService / SessionManager.scala] -> openSession()
   │
   ▼
[EngineRef.scala] -> getOrCreate()  <-- (Look up Zookeeper & call K8s API)
   │
   ├─► (If already running): Open TCP to the existing Pod IP on Zookeeper
   └─► (If not yet): Call K8s API to create Pod `kyuubi-user-spark-sql-anonymous-my-spark-8g-...-driver`
```

---

## 5. List of Source Files to Change & Status (Progress)

---

### 5.1. Backend Service & DTO Layer (`kyuubi-server/.../notebook`) [✅ 100% DONE]

- [`NotebookDocumentService.scala`](file:///root/kyuubi-custom/kyuubi-server/src/main/scala/org/apache/kyuubi/server/notebook/service/NotebookDocumentService.scala) [✅ Already exists]
- [`NotebookSessionService.scala`](file:///root/kyuubi-custom/kyuubi-server/src/main/scala/org/apache/kyuubi/server/notebook/service/NotebookSessionService.scala) [✅ UPDATED]
- [`PySparkRuntimeAdapter.scala`](file:///root/kyuubi-custom/kyuubi-server/src/main/scala/org/apache/kyuubi/server/notebook/runtime/PySparkRuntimeAdapter.scala) [✅ UPDATED]
- [`KyuubiSqlRuntimeAdapter.scala`](file:///root/kyuubi-custom/kyuubi-server/src/main/scala/org/apache/kyuubi/server/notebook/runtime/KyuubiSqlRuntimeAdapter.scala) [✅ UPDATED]

---

### 5.2. Python Engine Worker Patch (`externals/kyuubi-spark-sql-engine`) [✅ 100% DONE]

- [`execute_python.py`](file:///root/kyuubi-custom/externals/kyuubi-spark-sql-engine/src/main/resources/python/execute_python.py) [✅ UPDATED]

---

### 5.3. Web UI Frontend (`kyuubi-server/web-ui`) [✅ 100% DONE]

User interface development with Vue 3 + Element Plus.

- [`types.ts`](file:///root/kyuubi-custom/kyuubi-server/web-ui/src/api/notebook/types.ts) [✅ UPDATED]
- [`index.ts`](file:///root/kyuubi-custom/kyuubi-server/web-ui/src/api/notebook/index.ts) [✅ UPDATED]
- [`EngineConfigDialog.vue`](file:///root/kyuubi-custom/kyuubi-server/web-ui/src/views/notebook/components/EngineConfigDialog.vue) [✅ CREATED]
- [`NotebookSidebar.vue`](file:///root/kyuubi-custom/kyuubi-server/web-ui/src/views/notebook/components/NotebookSidebar.vue) [✅ UPDATED]
- [`index.vue`](file:///root/kyuubi-custom/kyuubi-server/web-ui/src/views/notebook/index.vue) [✅ UPDATED]
  - **Changes:** Added the Engine selection Dropdown & Settings button on the Header Bar. Switching Engine automatically saves to the DB & restarts the session. Fully handles the Optimistic Locking error.

---

## 6. Detailed Task Breakdown

### **Phase 1: Backend Routing & Session Integration [✅ 100% DONE]**
- [x] **Task 1.1:** Update `PySparkRuntimeAdapter.scala` and `KyuubiSqlRuntimeAdapter.scala` to insert `kyuubi.engine.share.level.subdomain` from `configuration` into `openSession`.
- [x] **Task 1.2:** Update `NotebookSessionService.scala` to pass `session.runtimeProfile` as the Subdomain overlay into `configuration` when opening a Session/Runtime.

### **Phase 2: Python Engine Worker Patch (`execute_python.py`) [✅ 100% DONE]**
- [x] **Task 2.1:** Apply the patch that automatically adds `kyuubi-session-pip` to `sys.path` when the Python Worker starts.
- [x] **Task 2.2:** Update the `magic_pip` function in `execute_python.py` to support the `%pip list` command.

### **Phase 3: Frontend Web UI Development [✅ 100% DONE]**
- [x] **Task 3.1:** Update the TypeScript interfaces in `api/notebook/types.ts` and the API helpers in `api/notebook/index.ts`.
- [x] **Task 3.2:** Create a standalone custom Engine Configuration Form Dialog (`EngineConfigDialog.vue`) with Validation rules for strict input control.
- [x] **Task 3.3:** Add the ⚙️ Engine Settings button in the Sidebar & the Engine picker in the Create Notebook dialog in `NotebookSidebar.vue`.
- [x] **Task 3.4:** Add the Engine selection Dropdown and the ⚙️ Engine Settings button on the Header Bar in `notebook/index.vue`.
- [x] **Task 3.5:** Handle the Engine switch event in the UI -> Call the API to update `runtimeProfile` & restart the session (Optimistic Locking error fixed).

### **Phase 4: Integration Testing & Verification [⏹ STARTING]**
- [ ] **Task 4.1:** Create Notebook A (runtimeProfile: `default`) and Notebook B (runtimeProfile: `heavy-engine`).
- [ ] **Task 4.2:** Check `kubectl get pods -n kyuubi` to confirm 2 independent Spark Driver Pods are created.
- [ ] **Task 4.3:** Try `%pip install` and `%pip list` in Notebook A and confirm that Notebooks with the same Subdomain automatically share libraries.

---

## 7. Detailed Code Change Steps for the New Architecture (Lazy Session & On-Demand Compute)

### 7.1. Web UI Frontend changes (`kyuubi-server/web-ui`):

1. **`NotebookSidebar.vue` (Create new Notebook dialog):**
   - Remove the Engine picker from the "Create new Notebook" form.
   - When the create Notebook form is submitted, only pass `name` and `language`, with default `runtimeProfile = null`.

2. **`index.vue` (Notebook editor & Header Bar):**
   - **Separate opening the Notebook from opening the Session:** When the user opens the Notebook page, the system only loads the Notebook data (`getNotebook`), and **does not call `ensureSession()` in the background**.
   - **Switch Engine Profile freely (`onEngineProfileChange`):**
     - Update `notebook.value.runtimeProfile = newProfile`.
     - Call `api.updateNotebook(id, { runtimeProfile: newProfile })` to save to the database.
     - If a Session is running in the background, call `stopSession()` to stop the old compute.
   - **Lazy Compute start (Lazy Run):**
     - When the user clicks **Run cell**, check whether there is an active Session; if not -> Call `ensureSession()`.
     - `ensureSession()` creates a new Session with the `runtimeProfile` just chosen, forcing Kyuubi Server to create the right K8s Engine Pod by Subdomain.

### 7.2. Backend Service changes (`kyuubi-server/.../notebook`):

1. **`NotebookSessionService.scala`:**
   - Make sure that in `create(...)`, `runtimeProfile` always takes priority from the latest `notebook.runtimeProfile` in the database.
   - In `ensureFor(...)`, if the Session has no active Runtime, start a new Runtime with `mergedConfig = Map("kyuubi.engine.share.level.subdomain" -> effectiveProfile)`.

---

## 8. Save Engine Profile to the DB — Backend-driven Spark Config

### 8.1. Problems Found (after Phases 1–3 were done)

After confirming that the new engine is created with the right subdomain, 2 more bugs were found:

1. **Spark resource config is not applied:** When running `spark.conf.get("spark.driver.memory")`, the result is always the Kyuubi default value, not the value configured in the Engine Profile (`driverMemory`, `executorMemory`...).
2. **Default engine in the UI ≠ the real backend:** The values shown for the "default" engine in the Frontend are hard-coded (`2g/4g`) and do not match the real values Kyuubi Server uses.

**Root cause:** `driverMemory`, `executorMemory`, `driverCores`, `executorCores` only exist in **frontend localStorage**. The Backend does not know these values at all — only `subdomain` is passed to `openSession()`, and the Spark resource configs are fully ignored.

### 8.2. Solution: Save Engine Profile to the DB

#### New flow after the fix:
```
Frontend → PUT /api/v1/engine-profiles/{subdomain}
         { sparkConfig: {"spark.driver.memory":"4g", "spark.executor.memory":"8g", ...} }
                │
DB: notebook_engine_profile { subdomain PK, owner, spark_config JSON, ... }
                │
NotebookSessionService.ensureFor()
    → store.getEngineProfile(subdomain)
    → mergedConfig += spark.driver.memory, spark.executor.memory, ...
                │
PySparkRuntimeAdapter.startRuntime(configuration)
    → openSession() with the full Spark config → Engine starts correctly
```

### 8.3. List of Files to Change

#### **DDL — Add a new table (3 dialects)**
- [`notebook-store-schema-1.0.0.sqlite.sql`](file:///root/kyuubi-custom/kyuubi-server/src/main/resources/sql/notebook/sqlite/notebook-store-schema-1.0.0.sqlite.sql) [⏹ NEEDS UPDATE]
- [`notebook-store-schema-1.0.0.mysql.sql`](file:///root/kyuubi-custom/kyuubi-server/src/main/resources/sql/notebook/mysql/notebook-store-schema-1.0.0.mysql.sql) [⏹ NEEDS UPDATE]
- [`notebook-store-schema-1.0.0.postgresql.sql`](file:///root/kyuubi-custom/kyuubi-server/src/main/resources/sql/notebook/postgresql/notebook-store-schema-1.0.0.postgresql.sql) [⏹ NEEDS UPDATE]

```sql
-- Add to the end of each DDL file:
CREATE TABLE IF NOT EXISTS notebook_engine_profile (
    subdomain  TEXT PRIMARY KEY NOT NULL,
    owner      TEXT NOT NULL,
    spark_config TEXT NOT NULL,   -- JSON: {"spark.driver.memory":"4g", ...}
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);
```

#### **Backend Scala**
- [`NotebookModels.scala`](file:///root/kyuubi-custom/kyuubi-server/src/main/scala/org/apache/kyuubi/server/notebook/api/NotebookModels.scala) [⏹ NEEDS UPDATE] — Add `case class EngineProfile`
- [`NotebookRequests.scala`](file:///root/kyuubi-custom/kyuubi-server/src/main/scala/org/apache/kyuubi/server/notebook/api/NotebookRequests.scala) [⏹ NEEDS UPDATE] — Add `class UpsertEngineProfileRequest`
- [`NotebookStore.scala`](file:///root/kyuubi-custom/kyuubi-server/src/main/scala/org/apache/kyuubi/server/notebook/store/NotebookStore.scala) [⏹ NEEDS UPDATE] — Add 4 methods: `upsertEngineProfile`, `getEngineProfile`, `listEngineProfiles`, `deleteEngineProfile`
- [`JDBCNotebookStore.scala`](file:///root/kyuubi-custom/kyuubi-server/src/main/scala/org/apache/kyuubi/server/notebook/store/JDBCNotebookStore.scala) [⏹ NEEDS UPDATE] — Implement the 4 methods above
- [`FileSystemNotebookStore.scala`](file:///root/kyuubi-custom/kyuubi-server/src/main/scala/org/apache/kyuubi/server/notebook/store/FileSystemNotebookStore.scala) [⏹ NEEDS UPDATE] — Implement stubs for the 4 methods
- `NotebookEngineProfileService.scala` [⏹ CREATE NEW] — CRUD service + `resolveSparkConfig(subdomain)`
- [`NotebookSessionService.scala`](file:///root/kyuubi-custom/kyuubi-server/src/main/scala/org/apache/kyuubi/server/notebook/service/NotebookSessionService.scala) [⏹ NEEDS UPDATE] — `ensureFor()` merges `engineSparkConfig` into `mergedConfig`
- [`NotebookManager.scala`](file:///root/kyuubi-custom/kyuubi-server/src/main/scala/org/apache/kyuubi/server/notebook/NotebookManager.scala) [⏹ NEEDS UPDATE] — Initialize `NotebookEngineProfileService` in `initialize()`
- `NotebookEngineProfilesResource.scala` [⏹ CREATE NEW] — REST CRUD endpoints `/api/v1/engine-profiles`
- `ApiRootResource.scala` [⏹ NEEDS UPDATE] — Register the sub-resource locator

#### **Frontend**
- [`types.ts`](file:///root/kyuubi-custom/kyuubi-server/web-ui/src/api/notebook/types.ts) [✅ DONE] — `EngineProfile` gets a `sparkConfig` field
- [`index.ts`](file:///root/kyuubi-custom/kyuubi-server/web-ui/src/api/notebook/index.ts) [✅ DONE] — Add `listEngineProfiles`, `upsertEngineProfile`, `deleteEngineProfile`
- [`EngineConfigDialog.vue`](file:///root/kyuubi-custom/kyuubi-server/web-ui/src/views/notebook/components/EngineConfigDialog.vue) [✅ DONE] — Migrate from localStorage to the API; translate form fields → Spark keys on save
- [`index.vue`](file:///root/kyuubi-custom/kyuubi-server/web-ui/src/views/notebook/index.vue) [✅ DONE] — `refreshEngineProfiles()` calls the API instead of reading localStorage

### 8.4. Rules to Translate Form Fields → Spark Config Keys

| Form Field (UI) | Spark Config Key |
|---|---|
| `driverMemory` | `spark.driver.memory` |
| `driverCores` | `spark.driver.cores` |
| `executorMemory` | `spark.executor.memory` |
| `executorCores` | `spark.executor.cores` |
| `executorInstances` | `spark.executor.instances` |
| `customConfigs` (map) | merged directly |

### 8.5. Task Breakdown — Phase 5

#### **Phase 5: Engine Profile DB Storage [▶ IN PROGRESS]**
- [x] **Task 5.1:** Add the `notebook_engine_profile` DDL to all 3 dialects (sqlite, mysql, postgresql). [✅ DONE]
- [x] **Task 5.2:** Add `case class EngineProfile` + `UpsertEngineProfileRequest` to the model/request files. [✅ DONE]
- [x] **Task 5.3:** Add 4 methods to the `NotebookStore` trait + implement them in `JDBCNotebookStore` + stubs in `FileSystemNotebookStore`. [✅ DONE]
- [x] **Task 5.4:** Create `NotebookEngineProfileService.scala` with `resolveSparkConfig()`. [✅ DONE]
- [x] **Task 5.5:** Update `NotebookSessionService.ensureFor()` — look up the profile config and merge it into `mergedConfig`. [✅ DONE]
- [x] **Task 5.6:** Create `NotebookEngineProfilesResource.scala` + register it in `ApiRootResource`. [✅ DONE]
- [x] **Task 5.7:** Update the Frontend — `types.ts`, `api/index.ts`, `EngineConfigDialog.vue`, `index.vue`. [✅ DONE]
- [ ] **Task 5.8:** Verification: Create a "heavy" profile with `spark.driver.memory=4g`, run `spark.conf.get("spark.driver.memory")`, confirm the output is `4g`.
