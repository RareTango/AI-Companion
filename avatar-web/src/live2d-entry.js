// Loaded only after live2dcubismcore.min.js (the Cubism 4 runtime) is present,
// because pixi-live2d-display/cubism4 checks for it when this module runs.
import * as PIXI from 'pixi.js';
import { Live2DModel } from 'pixi-live2d-display/cubism4';

window.PIXI = PIXI;
Live2DModel.registerTicker(PIXI.Ticker);
window.AvatarLive2D = { PIXI, Live2DModel };
