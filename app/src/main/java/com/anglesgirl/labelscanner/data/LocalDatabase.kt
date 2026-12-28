package com.anglesgirl.labelscanner.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** 本地业务数据库：扫描记录、69 码映射和台账镜像共用一个事务数据库。 */
class LocalDatabase private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE records (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                barcodes TEXT NOT NULL DEFAULT '',
                ocr_text TEXT NOT NULL DEFAULT '',
                supplier TEXT NOT NULL DEFAULT 'NA',
                serial_number TEXT NOT NULL DEFAULT '',
                material_code TEXT NOT NULL DEFAULT '',
                second_material_code TEXT NOT NULL DEFAULT '',
                quantity INTEGER NOT NULL DEFAULT 1,
                production_date TEXT NOT NULL DEFAULT '',
                ean69 TEXT NOT NULL DEFAULT '',
                material_from_ean69 INTEGER NOT NULL DEFAULT 0,
                model TEXT NOT NULL DEFAULT '',
                color TEXT NOT NULL DEFAULT '',
                toner_model TEXT NOT NULL DEFAULT '',
                tray_code TEXT NOT NULL DEFAULT '',
                box_code TEXT NOT NULL DEFAULT '',
                slip_no TEXT NOT NULL DEFAULT '',
                location TEXT NOT NULL DEFAULT ''
            )"""
        )
        db.execSQL("CREATE UNIQUE INDEX records_serial_index ON records(serial_number) WHERE serial_number <> ''")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_records_tray ON records(tray_code)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_records_slip ON records(slip_no)")
        db.execSQL(
            """CREATE TABLE barcode69_lookup (
                ean69 TEXT PRIMARY KEY NOT NULL,
                material_code TEXT NOT NULL,
                model TEXT NOT NULL DEFAULT '',
                updated_at INTEGER NOT NULL
            )"""
        )
        createAppMetadataTable(db)
        createLedgerTables(db)
        createCountTables(db)
        createSlipTable(db)
        createSlipFilesTable(db)
        createReconcileTables(db)
    }

    /** 单据表：送货单/退货单照片 + 编号；导出 Excel 时按单号归集托盘。 */
    private fun createSlipTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS slips (
                slip_no TEXT PRIMARY KEY NOT NULL,
                photo_path TEXT NOT NULL DEFAULT '',
                created_at INTEGER NOT NULL DEFAULT 0,
                quantity INTEGER NOT NULL DEFAULT 0,
                box_count INTEGER NOT NULL DEFAULT 0,
                material_code TEXT NOT NULL DEFAULT ''
            )"""
        )
    }

    /** 单据附件表：一张单据可附多个单独文件（表格/图片等），导出 Excel 时一并拷入工作表。 */
    private fun createSlipFilesTable(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS slip_files (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                slip_no TEXT NOT NULL,
                file_path TEXT NOT NULL,
                file_name TEXT NOT NULL,
                created_at INTEGER NOT NULL DEFAULT 0
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_slip_files_slip ON slip_files(slip_no)")
    }

    /**
     * 对单匹配表（vc71）：会话（单）+ 应收行 + 已扫台。
     * 中途退出/杀进程后靠这三张表恢复未完成会话；确认前不写入库记录。
     */
    private fun createReconcileTables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS reconcile_sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                title TEXT NOT NULL DEFAULT '',
                tray_code TEXT NOT NULL DEFAULT '',
                status TEXT NOT NULL DEFAULT 'open',
                created_at INTEGER NOT NULL DEFAULT 0,
                confirmed_at INTEGER NOT NULL DEFAULT 0
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS reconcile_lines (
                session_id INTEGER NOT NULL,
                idx INTEGER NOT NULL,
                material_code TEXT NOT NULL,
                description TEXT NOT NULL DEFAULT '',
                expected INTEGER NOT NULL DEFAULT 0,
                location TEXT NOT NULL DEFAULT '',
                PRIMARY KEY (session_id, idx)
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS reconcile_units (
                session_id INTEGER NOT NULL,
                serial_number TEXT NOT NULL,
                material_code TEXT NOT NULL,
                line_idx INTEGER NOT NULL,
                production_date TEXT NOT NULL DEFAULT '',
                ean69 TEXT NOT NULL DEFAULT '',
                model TEXT NOT NULL DEFAULT '',
                scanned_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (session_id, serial_number)
            )"""
        )
    }

    /** v3 台账本地镜像：库存按（物料、库位、托盘）定位，流水按 client_id 去重。 */
    private fun createLedgerTables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS ledger_stock (
                material_code TEXT NOT NULL,
                location TEXT NOT NULL,
                tray_code TEXT NOT NULL,
                balance INTEGER NOT NULL DEFAULT 0,
                updated_at INTEGER NOT NULL DEFAULT 0,
                dirty INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (material_code, location, tray_code)
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS ledger_movements (
                client_id TEXT PRIMARY KEY NOT NULL,
                move_type TEXT NOT NULL,
                material_code TEXT NOT NULL,
                quantity INTEGER NOT NULL,
                location TEXT NOT NULL,
                tray_code TEXT NOT NULL,
                balance_after INTEGER NOT NULL,
                created_at INTEGER NOT NULL,
                dirty INTEGER NOT NULL DEFAULT 0
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ledger_stock_material ON ledger_stock(material_code)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_ledger_movements_material ON ledger_movements(material_code)")
    }

    /**
     * 非 WMS 清点本地表：行粒度（托盘号，物料编码，标签日期）→ 数量，三者合起来是主键。
     * 与台账互不干扰：不碰 ledger_stock 结存、不产生 ledger_movements 流水。
     * count_tombstones 是删除墓碑：删本地行时记一条，同步时删远程行，拉取时跳过墓碑里的行防复活。
     */
    private fun createCountTables(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS count_records (
                tray_code TEXT NOT NULL,
                material_code TEXT NOT NULL,
                label_date TEXT NOT NULL,
                quantity INTEGER NOT NULL,
                created_at INTEGER NOT NULL DEFAULT 0,
                dirty INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (tray_code, material_code, label_date)
            )"""
        )
        db.execSQL(
            """CREATE TABLE IF NOT EXISTS count_tombstones (
                tray_code TEXT NOT NULL,
                material_code TEXT NOT NULL,
                label_date TEXT NOT NULL,
                deleted_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (tray_code, material_code, label_date)
            )"""
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_count_material ON count_records(material_code)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_count_tray ON count_records(tray_code)")
    }

    private fun createAppMetadataTable(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS app_metadata (key TEXT PRIMARY KEY NOT NULL, value TEXT NOT NULL)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_records_tray ON records(tray_code)")
        }
        if (oldVersion < 3) {
            // v3：老库补齐库位列及台账表；已存在记录和同步流水不动。
            if (!hasColumn(db, "records", "location")) {
                db.execSQL("ALTER TABLE records ADD COLUMN location TEXT NOT NULL DEFAULT ''")
            }
            createLedgerTables(db)
            createAppMetadataTable(db)
        }
        if (oldVersion < 4) {
            // v4：双码标签的第二物料编码（“二中心编码”），只存本地、不进导出模板。
            if (!hasColumn(db, "records", "second_material_code")) {
                db.execSQL("ALTER TABLE records ADD COLUMN second_material_code TEXT NOT NULL DEFAULT ''")
            }
        }
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // WAL + NORMAL：写事务不再每次全量 fsync，数据多了保存明显更快；
        // 断电最多丢最后一个事务，对本地采集数据可接受（导出/同步另有副本）。
        db.enableWriteAheadLogging()
        try { db.execSQL("PRAGMA synchronous=NORMAL") } catch (_: Exception) { }
    }

    override fun onOpen(db: SQLiteDatabase) {
        super.onOpen(db)
        if (db.isReadOnly) return
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_barcode69_material ON barcode69_lookup(material_code)")
        // 69 对照表补型号列（2026-12-21：69↔物料↔型号三者互查/比对）
        if (!hasColumn(db, "barcode69_lookup", "model")) {
            db.execSQL("ALTER TABLE barcode69_lookup ADD COLUMN model TEXT NOT NULL DEFAULT ''")
        }
        // 自愈旧 v3 数据库：缺少哪张新增表/字段就补齐，已存在数据不受影响。
        createLedgerTables(db)
        createCountTables(db)
        createAppMetadataTable(db)
        createSlipTable(db)
        createSlipFilesTable(db)
        createReconcileTables(db)
        if (!hasColumn(db, "slips", "quantity")) {
            db.execSQL("ALTER TABLE slips ADD COLUMN quantity INTEGER NOT NULL DEFAULT 0")
        }
        if (!hasColumn(db, "slips", "box_count")) {
            db.execSQL("ALTER TABLE slips ADD COLUMN box_count INTEGER NOT NULL DEFAULT 0")
        }
        if (!hasColumn(db, "slips", "material_code")) {
            db.execSQL("ALTER TABLE slips ADD COLUMN material_code TEXT NOT NULL DEFAULT ''")
        }
        if (!hasColumn(db, "records", "location")) {
            db.execSQL("ALTER TABLE records ADD COLUMN location TEXT NOT NULL DEFAULT ''")
        }
        if (!hasColumn(db, "records", "second_material_code")) {
            db.execSQL("ALTER TABLE records ADD COLUMN second_material_code TEXT NOT NULL DEFAULT ''")
        }
        if (!hasColumn(db, "records", "slip_no")) {
            db.execSQL("ALTER TABLE records ADD COLUMN slip_no TEXT NOT NULL DEFAULT ''")
        }
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_records_slip ON records(slip_no)")
    }

    private fun hasColumn(db: SQLiteDatabase, table: String, column: String): Boolean {
        db.rawQuery("PRAGMA table_info($table)", null).use { cursor ->
            while (cursor.moveToNext()) {
                if (cursor.getString(1) == column) return true
            }
        }
        return false
    }

    companion object {
        private const val DB_NAME = "label_scanner.db"
        private const val DB_VERSION = 4

        @Volatile private var instance: LocalDatabase? = null

        fun get(context: Context): LocalDatabase =
            instance ?: synchronized(this) {
                instance ?: LocalDatabase(context).also { instance = it }
            }
    }
}
