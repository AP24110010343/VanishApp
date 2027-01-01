// Exits with 1 if a library in <folder>/node_modules is older than the first version without known security holes.
const fs = require("fs");
const path = require("path");

const SAFE = { ws: "8.23.4", "socket.io-parser": "4.2.8", "socket.io-adapter": "2.5.9", "engine.io": "6.6.13" };

function isOlder(version, minimum) {
    const a = version.split("-")[0].split(".").map(Number);
    const b = minimum.split(".").map(Number);
    for (let i = 0; i < 3; i++) {
        if (a[i] !== b[i]) return a[i] < b[i];
    }
    return false;
}

function findOld(folder) {
    return Object.keys(SAFE).filter((name) => {
        try {
            const file = path.join(folder, "node_modules", name, "package.json");
            return isOlder(JSON.parse(fs.readFileSync(file, "utf8")).version, SAFE[name]);
        } catch {
            return true; // missing or unreadable
        }
    });
}

if (require.main === module) {
    const old = findOld(process.argv[2] || __dirname);
    if (old.length > 0) console.log("Needs an update: " + old.join(", "));
    process.exit(old.length > 0 ? 1 : 0);
} else {
    module.exports = { isOlder, findOld };
}
