import pkg from "../../package.json";

/** Web 前端版本：唯一来源是 package.json（构建时注入/打包）。 */
export const WEB_VERSION = String((pkg as any)?.version || "0.0.0");
