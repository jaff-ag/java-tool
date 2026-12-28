# LeakScanner

A single-file Java tool that scans source code for database connections, statements and result sets that may be left unclosed.

## Requirements

- JDK 11 or newer (a JRE is not enough)
- No external libraries

The scanner only parses your source code. It does not run it, and it does not need your project's dependencies.

## Usage

```bash
java LeakScanner.java <projectDir> [--csv=report.csv] [--acquire=method1,method2] [--close=Class.method]
```

| Option | Description |
|---|---|
| `<projectDir>` | Folder to scan, including subfolders |
| `--csv=<file>` | Also save the findings to a CSV file |
| `--acquire=<names>` | Comma-separated names of your own methods that open a connection. Findings are reported as HIGH |
| `--close=<names>` | Comma-separated names of your own methods that close a resource, as `method` or `Class.method` |

Examples:

```bash
java LeakScanner.java ./my-project
java LeakScanner.java ./my-project --csv=report.csv
java LeakScanner.java ./my-project --acquire=getDb,openConn
java LeakScanner.java ./my-project --close=DatabaseUtility.clear
```

Folders named `target`, `build`, `out`, `.git` and `node_modules` are skipped, except those inside a `src` folder.

## What it detects

| Level | Methods or classes |
|---|---|
| HIGH | `getConnection`, `getConn`, `openConnection`, `newConnection`, `createConnection`, `openSession`, `openStatelessSession`, `createSession`, `createEntityManager`, `createChannel`, `borrowObject`, `getResource` (on a pool), `new Socket`, `new ServerSocket`, `new Jedis` |
| MEDIUM | `createStatement`, `prepareStatement`, `prepareCall` |
| LOW | `executeQuery`, `getResultSet`, `getGeneratedKeys` |
| REVIEW | A resource that is returned, stored in a field or array, or passed to another call |

## Output

```
[HIGH] /path/to/Sample2Service.java:29  getListDepartment()
    ds.getConnection()
    -> 'conn' is never closed.

Scanned 1 files. Findings: 1 {HIGH=1}
```

| Exit code | Meaning |
|---|---|
| 0 | No findings, or REVIEW findings only |
| 1 | At least one HIGH, MEDIUM or LOW finding |
| 2 | Wrong arguments, no `.java` files found, or no JDK |

If a file cannot be fully parsed, the scanner prints a `WARNING` line. Check that file by hand.

## What counts as closed

- The resource is used in try-with-resources
- `close()` or `disconnect()` is called on it inside `finally`
- It is passed inside `finally` to a helper whose name starts with `close`, `release`, `return` or `free`, or to a method listed in `--close`

## How to fix a finding

Use try-with-resources:

```java
try (Connection conn = ds.getConnection();
PreparedStatement ps = conn.prepareStatement(sql);
ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
        // read the row
        }
        }
```

## Limitations

A clean report does not prove there are no leaks.

- Each method is checked on its own, so a connection is not followed into other methods.
- Close helpers are trusted by name. The scanner does not check what they do.
- Some leaks can be missed, such as a variable reassigned in a loop or a `close()` that only runs under some condition.

To catch leaks while the application runs, enable leak detection in your connection pool if it has it (in HikariCP, `leakDetectionThreshold`).
