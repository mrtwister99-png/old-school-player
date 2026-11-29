// osp-skin náhled: náhrada nativní strany aplikace. Povely z app.js jdou rodičovské stránce
// (ovládací panel náhledu), která odpovídá ukázkovými daty. Nic se nepřehrává.
'use strict';
window.ospNative = {
  postMessage(json) { parent.postMessage({ osp: json }, location.origin); },
};
