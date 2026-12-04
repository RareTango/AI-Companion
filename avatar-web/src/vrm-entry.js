import * as THREE from 'three';
import { GLTFLoader } from 'three/addons/loaders/GLTFLoader.js';
import { VRMLoaderPlugin, VRMUtils } from '@pixiv/three-vrm';

window.AvatarVRM = { THREE, GLTFLoader, VRMLoaderPlugin, VRMUtils };
