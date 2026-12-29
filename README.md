# listbook-extensions

Repositorio de extensiones para **Listbook** (solo WeLib por ahora), al estilo de los repos de extensiones de Cloudstream.

## Cómo lo usa la app
En la app: **Extensiones → Repositorio de extensiones** pega la URL del `index.json` (raw) y pulsa **Buscar actualizaciones** / **Instalar**.

URL (una vez publicado):
```
https://raw.githubusercontent.com/Isak820/listbook-extensions/main/index.json
```

## Formato
- `index.json`: índice con la lista de extensiones (id, version, versionCode, pkg, sourceClass).
- `pkg`: URL a un `.jar` DEX (dalvik) que implementa `com.app.listbook.extension.BookSource` (del módulo `:source-api` de Listbook).

## Nota
WeLib (`la.welib.org`) está protegido por Cloudflare, por lo que el acceso puede fallar desde clientes HTTP simples; la extensión incluida en la app intenta cargar con WebView en el dispositivo.
