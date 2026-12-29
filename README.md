# listbook-extensions

Repositorio de extensiones para **Listbook** (WeLib).

## Cómo lo usa la app
En la app: **Extensiones → Repositorio de extensiones** pega la URL del `index.json` (raw) y pulsa **Buscar actualizaciones** / **Instalar**.

URL:
```
https://raw.githubusercontent.com/Isak820/listbook-extensions/main/index.json
```

## Formato
- `index.json`: índice con la lista de extensiones (id, version, versionCode, pkg, sourceClass).
- `pkg`: URL a un `.jar` (DEX) que implementa `com.app.listbook.extension.BookSource` (del módulo `:source-api` de Listbook).
