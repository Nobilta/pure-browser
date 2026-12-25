const fs = require('node:fs');
const path = require('node:path');
const assets = process.env.PURE_TEST_ASSETS || path.join(__dirname, '../../app/src/main/assets');
exports.readAsset = name => fs.readFileSync(path.join(assets, name), 'utf8');
