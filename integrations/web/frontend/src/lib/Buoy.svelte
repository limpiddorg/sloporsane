<script lang="ts">
  import logo from '../assets/logo-white.png';
  const id = $props.id();
</script>
<!-- The supplied image's luminance is the height map: white and colored sections
     receive different recess depths, rather than flattening the logo to a mask. -->
<svg class="buoy-mark" viewBox="0 0 913 903" aria-hidden="true">
  <defs><filter id={id} x="-10%" y="-10%" width="120%" height="120%" color-interpolation-filters="sRGB">
    <feColorMatrix in="SourceGraphic" type="luminanceToAlpha" result="height" />
    <feGaussianBlur in="height" stdDeviation="1.5" result="softHeight" />
    <feDiffuseLighting in="softHeight" surfaceScale="-12" diffuseConstant="1" lighting-color="#596364" result="relief"><feDistantLight azimuth="225" elevation="35" /></feDiffuseLighting>
    <feComposite in="relief" in2="SourceAlpha" operator="in" />
  </filter></defs>
  <image href={logo} width="913" height="903" filter={`url(#${id})`} />
</svg>
