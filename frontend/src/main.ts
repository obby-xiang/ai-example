/**
 * 应用入口：Vue 3 + TS + Pinia + Router + Element Plus + vue-i18n
 * + Tailwind（preflight=false）。
 *
 * SpreadJS 已改为**按需动态加载**（`utils/spreadjs.ts` 的 loadSpreadCore）：入口不再
 * 静态 import 它，故首屏 chunk 不背 6.2MB 的 spreadjs 包（只有真正渲染表格的页面
 * 才经动态 import 拉取，中文 Culture 与 LicenseKey 在那一刻各自设置）。
 *
 * 语言：i18n 实例由 `locales/index.ts` 装配，Element Plus 的 locale 改由 `App.vue`
 * 的 `<el-config-provider>` 下发（入口不再传静态 locale，否则切语言后内建文案不跟随）。
 */

import { createApp, type Component } from 'vue'
import { createPinia } from 'pinia'
import ElementPlusPlugin from 'element-plus'
import 'element-plus/dist/index.css'
import {
  AddLocation, Aim, AlarmClock, Apple, ArrowDownBold, ArrowDown,
  ArrowLeftBold, ArrowLeft, ArrowRightBold, ArrowRight, ArrowUpBold, ArrowUp,
  Avatar, Back, Baseball, Basketball, BellFilled, Bell,
  Bicycle, BottomLeft, BottomRight, Bottom, Bowl, Box,
  Briefcase, BrushFilled, Brush, Burger, Calendar, CameraFilled,
  Camera, CaretBottom, CaretLeft, CaretRight, CaretTop, Cellphone,
  ChatDotRound, ChatDotSquare, ChatLineRound, ChatLineSquare, ChatRound, ChatSquare,
  Check, Checked, Cherry, Chicken, ChromeFilled, CircleCheckFilled,
  CircleCheck, CircleCloseFilled, CircleClose, CirclePlusFilled, CirclePlus, Clock,
  CloseBold, Close, Cloudy, CoffeeCup, Coffee, Coin,
  ColdDrink, CollectionTag, Collection, Comment, Compass, Connection,
  Coordinate, CopyDocument, Cpu, CreditCard, Crop, DArrowLeft,
  DArrowRight, DCaret, DataAnalysis, DataBoard, DataLine, DeleteFilled,
  DeleteLocation, Delete, Dessert, Discount, DishDot, Dish,
  DocumentAdd, DocumentChecked, DocumentCopy, DocumentDelete, DocumentRemove, Document,
  Download, Drizzling, EditPen, Edit, ElemeFilled, Eleme,
  ElementPlus, Expand, Failed, Female, Files, Film,
  Filter, Finished, FirstAidKit, Flag, Fold, FolderAdd,
  FolderChecked, FolderDelete, FolderOpened, FolderRemove, Folder, Food,
  Football, ForkSpoon, Fries, FullScreen, GobletFull, GobletSquareFull,
  GobletSquare, Goblet, GoldMedal, GoodsFilled, Goods, Grape,
  Grid, Guide, Handbag, Headset, HelpFilled, Help,
  Hide, Histogram, HomeFilled, HotWater, House, IceCreamRound,
  IceCreamSquare, IceCream, IceDrink, IceTea, InfoFilled, Iphone,
  Key, KnifeFork, Lightning, Link, List, Loading,
  LocationFilled, LocationInformation, Location, Lock, Lollipop, MagicStick,
  Magnet, Male, Management, MapLocation, Medal, Memo,
  Menu, MessageBox, Message, Mic, Microphone, MilkTea,
  Minus, Money, Monitor, MoonNight, Moon, MoreFilled,
  More, MostlyCloudy, Mouse, Mug, MuteNotification, Mute,
  NoSmoking, Notebook, Notification, Odometer, OfficeBuilding, Open,
  Operation, Opportunity, Orange, Paperclip, PartlyCloudy, Pear,
  PhoneFilled, Phone, PictureFilled, PictureRounded, Picture, PieChart,
  Place, Platform, Plus, Pointer, Position, Postcard,
  Pouring, Present, PriceTag, Printer, Promotion, QuartzWatch,
  QuestionFilled, Rank, ReadingLamp, Reading, RefreshLeft, RefreshRight,
  Refresh, Refrigerator, RemoveFilled, Remove, Right, ScaleToOriginal,
  School, Scissor, Search, Select, Sell, SemiSelect,
  Service, SetUp, Setting, Share, Ship, Shop,
  ShoppingBag, ShoppingCartFull, ShoppingCart, ShoppingTrolley, Smoking, Soccer,
  SoldOut, SortDown, SortUp, Sort, Stamp, StarFilled,
  Star, Stopwatch, SuccessFilled, Sugar, SuitcaseLine, Suitcase,
  Sunny, Sunrise, Sunset, SwitchButton, SwitchFilled, Switch,
  TakeawayBox, Ticket, Tickets, Timer, ToiletPaper, Tools,
  TopLeft, TopRight, Top, TrendCharts, TrophyBase, Trophy,
  TurnOff, Umbrella, Unlock, UploadFilled, Upload, UserFilled,
  User, Van, VideoCameraFilled, VideoCamera, VideoPause, VideoPlay,
  View, WalletFilled, Wallet, WarnTriangleFilled, WarningFilled, Warning,
  Watch, Watermelon, WindPower, ZoomIn, ZoomOut
} from '@element-plus/icons-vue'

import App from './App.vue'
import router from './router'
import i18n from './locales'
import { useLocaleStore } from './stores/locale'
import { logCaughtError } from '@/utils/log-caught-error'
import './styles/main.css'

const app = createApp(App)
const pinia = createPinia()

app.use(pinia)
app.use(i18n)
app.use(router)
app.use(ElementPlusPlugin)

// 启动恢复语言（i18n / <html lang> / localStorage / dayjs 一次到位）
useLocaleStore(pinia).init()

type ElementPlusIconModule = typeof import('@element-plus/icons-vue')

const ElementPlusIcons: ElementPlusIconModule = {
  AddLocation, Aim, AlarmClock, Apple, ArrowDownBold, ArrowDown,
  ArrowLeftBold, ArrowLeft, ArrowRightBold, ArrowRight, ArrowUpBold, ArrowUp,
  Avatar, Back, Baseball, Basketball, BellFilled, Bell,
  Bicycle, BottomLeft, BottomRight, Bottom, Bowl, Box,
  Briefcase, BrushFilled, Brush, Burger, Calendar, CameraFilled,
  Camera, CaretBottom, CaretLeft, CaretRight, CaretTop, Cellphone,
  ChatDotRound, ChatDotSquare, ChatLineRound, ChatLineSquare, ChatRound, ChatSquare,
  Check, Checked, Cherry, Chicken, ChromeFilled, CircleCheckFilled,
  CircleCheck, CircleCloseFilled, CircleClose, CirclePlusFilled, CirclePlus, Clock,
  CloseBold, Close, Cloudy, CoffeeCup, Coffee, Coin,
  ColdDrink, CollectionTag, Collection, Comment, Compass, Connection,
  Coordinate, CopyDocument, Cpu, CreditCard, Crop, DArrowLeft,
  DArrowRight, DCaret, DataAnalysis, DataBoard, DataLine, DeleteFilled,
  DeleteLocation, Delete, Dessert, Discount, DishDot, Dish,
  DocumentAdd, DocumentChecked, DocumentCopy, DocumentDelete, DocumentRemove, Document,
  Download, Drizzling, EditPen, Edit, ElemeFilled, Eleme,
  ElementPlus, Expand, Failed, Female, Files, Film,
  Filter, Finished, FirstAidKit, Flag, Fold, FolderAdd,
  FolderChecked, FolderDelete, FolderOpened, FolderRemove, Folder, Food,
  Football, ForkSpoon, Fries, FullScreen, GobletFull, GobletSquareFull,
  GobletSquare, Goblet, GoldMedal, GoodsFilled, Goods, Grape,
  Grid, Guide, Handbag, Headset, HelpFilled, Help,
  Hide, Histogram, HomeFilled, HotWater, House, IceCreamRound,
  IceCreamSquare, IceCream, IceDrink, IceTea, InfoFilled, Iphone,
  Key, KnifeFork, Lightning, Link, List, Loading,
  LocationFilled, LocationInformation, Location, Lock, Lollipop, MagicStick,
  Magnet, Male, Management, MapLocation, Medal, Memo,
  Menu, MessageBox, Message, Mic, Microphone, MilkTea,
  Minus, Money, Monitor, MoonNight, Moon, MoreFilled,
  More, MostlyCloudy, Mouse, Mug, MuteNotification, Mute,
  NoSmoking, Notebook, Notification, Odometer, OfficeBuilding, Open,
  Operation, Opportunity, Orange, Paperclip, PartlyCloudy, Pear,
  PhoneFilled, Phone, PictureFilled, PictureRounded, Picture, PieChart,
  Place, Platform, Plus, Pointer, Position, Postcard,
  Pouring, Present, PriceTag, Printer, Promotion, QuartzWatch,
  QuestionFilled, Rank, ReadingLamp, Reading, RefreshLeft, RefreshRight,
  Refresh, Refrigerator, RemoveFilled, Remove, Right, ScaleToOriginal,
  School, Scissor, Search, Select, Sell, SemiSelect,
  Service, SetUp, Setting, Share, Ship, Shop,
  ShoppingBag, ShoppingCartFull, ShoppingCart, ShoppingTrolley, Smoking, Soccer,
  SoldOut, SortDown, SortUp, Sort, Stamp, StarFilled,
  Star, Stopwatch, SuccessFilled, Sugar, SuitcaseLine, Suitcase,
  Sunny, Sunrise, Sunset, SwitchButton, SwitchFilled, Switch,
  TakeawayBox, Ticket, Tickets, Timer, ToiletPaper, Tools,
  TopLeft, TopRight, Top, TrendCharts, TrophyBase, Trophy,
  TurnOff, Umbrella, Unlock, UploadFilled, Upload, UserFilled,
  User, Van, VideoCameraFilled, VideoCamera, VideoPause, VideoPlay,
  View, WalletFilled, Wallet, WarnTriangleFilled, WarningFilled, Warning,
  Watch, Watermelon, WindPower, ZoomIn, ZoomOut
}

for (const [name, component] of Object.entries(ElementPlusIcons)) {
  app.component(name, component as Component)
}

app.config.errorHandler = (error) => {
  logCaughtError(error, 'vue:uncaught', {dedupe: true})
}

app.mount('#app')
